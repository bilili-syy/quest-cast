package server

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync"
	"testing"
	"time"

	"questcast-desktop/internal/diag"
	"questcast-desktop/internal/files"
	"questcast-desktop/internal/handoff"
	"questcast-desktop/internal/input"
	"questcast-desktop/internal/pairing"
	"questcast-desktop/internal/protocol"
	"questcast-desktop/internal/settings"
	"questcast-desktop/internal/ws"
	"questcast-desktop/web"
)

type spyInputBackend struct {
	mu     sync.Mutex
	events []protocol.ControlInputPayload
}

func (s *spyInputBackend) Execute(ev protocol.ControlInputPayload) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.events = append(s.events, ev)
	return nil
}

func (s *spyInputBackend) count() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	return len(s.events)
}

func newTestServer(t *testing.T) (*Server, *spyInputBackend, *[]string) {
	t.Helper()
	spy := &spyInputBackend{}
	var opened []string
	var openMu sync.Mutex
	hm := handoff.NewManager(func(targetURL string) error {
		openMu.Lock()
		opened = append(opened, targetURL)
		openMu.Unlock()
		return nil
	}, handoff.NewMemoryClipboard())

	fileStore, err := files.NewStore(t.TempDir(), 4*1024*1024)
	if err != nil {
		t.Fatalf("new test file store: %v", err)
	}

	srv := New(Config{
		DeviceID:      "pc-test-01",
		DeviceName:    "Test PC",
		HTTPPort:      18765,
		LanIPFunc:     func() string { return "192.168.1.10" },
		WSAuthTimeout: 500 * time.Millisecond,
		Pairing:       pairing.NewManager(10*time.Minute, 2*time.Hour),
		Input:         input.NewController(spy),
		Handoff:       hm,
		Files:         fileStore,
		ABR:           protocol.NewAdaptiveBitrateController(6000),
		WebFS:         web.Assets,
	})
	return srv, spy, &opened
}

func localReq(method, path string, body *strings.Reader) *http.Request {
	var r *http.Request
	if body != nil {
		r = httptest.NewRequest(method, "http://127.0.0.1:18765"+path, body)
	} else {
		r = httptest.NewRequest(method, "http://127.0.0.1:18765"+path, nil)
	}
	r.RemoteAddr = "127.0.0.1:50000"
	return r
}

func TestDNSRebindingAndCORSHardening(t *testing.T) {
	srv, _, _ := newTestServer(t)

	// 1. DNS Rebinding: unknown/external Host rejected with 421 Misdirected Request
	evilHostReq := httptest.NewRequest(http.MethodGet, "http://evil.com:18765/api/info", nil)
	evilHostReq.RemoteAddr = "127.0.0.1:50000"
	evilHostRec := httptest.NewRecorder()
	srv.Handler().ServeHTTP(evilHostRec, evilHostReq)
	if evilHostRec.Code != http.StatusMisdirectedRequest {
		t.Fatalf("expected 421 Misdirected Request for Host=evil.com, got %d", evilHostRec.Code)
	}

	// DNS Rebinding on root / also rejected with 421
	evilRootReq := httptest.NewRequest(http.MethodGet, "http://attacker.local/index.html", nil)
	evilRootReq.RemoteAddr = "127.0.0.1:50000"
	evilRootRec := httptest.NewRecorder()
	srv.Handler().ServeHTTP(evilRootRec, evilRootReq)
	if evilRootRec.Code != http.StatusMisdirectedRequest {
		t.Fatalf("expected 421 for Host=attacker.local on /, got %d", evilRootRec.Code)
	}

	// 2. Wildcard CORS is NEVER emitted on /api/info
	infoReq := localReq(http.MethodGet, "/api/info", nil)
	infoRec := httptest.NewRecorder()
	srv.Handler().ServeHTTP(infoRec, infoReq)
	if infoRec.Code != http.StatusOK {
		t.Fatalf("expected 200 on loopback /api/info, got %d", infoRec.Code)
	}
	if acao := infoRec.Header().Get("Access-Control-Allow-Origin"); acao == "*" {
		t.Fatalf("wildcard Access-Control-Allow-Origin: * must never be emitted")
	}

	// Foreign Origin on /api/* is rejected with 403
	crossReq := localReq(http.MethodGet, "/api/info", nil)
	crossReq.Header.Set("Origin", "https://evil.com")
	crossRec := httptest.NewRecorder()
	srv.Handler().ServeHTTP(crossRec, crossReq)
	if crossRec.Code != http.StatusForbidden {
		t.Fatalf("expected 403 for foreign Origin on /api/info, got %d", crossRec.Code)
	}
	if crossRec.Header().Get("Access-Control-Allow-Origin") != "" {
		t.Fatalf("expected no ACAO header on rejected cross-origin request")
	}

	// Same-port LAN Origin is allowed with exact reflected origin (never *)
	lanOptReq := localReq(http.MethodOptions, "/api/files/upload", nil)
	lanOptReq.Header.Set("Origin", "http://192.168.1.25:18765")
	lanOptRec := httptest.NewRecorder()
	srv.Handler().ServeHTTP(lanOptRec, lanOptReq)
	if lanOptRec.Code != http.StatusNoContent {
		t.Fatalf("expected 204 for LAN same-port preflight, got %d", lanOptRec.Code)
	}
	if got := lanOptRec.Header().Get("Access-Control-Allow-Origin"); got != "http://192.168.1.25:18765" {
		t.Fatalf("expected reflected LAN origin, got %q", got)
	}
}

func TestHTTPEndpointsAdminCookieAndCSRFGuards(t *testing.T) {
	srv, _, opened := newTestServer(t)

	// 1. Embedded Web UI at / on loopback sets HttpOnly SameSite=Strict qc_admin cookie
	reqRoot := localReq(http.MethodGet, "/", nil)
	recRoot := httptest.NewRecorder()
	srv.Handler().ServeHTTP(recRoot, reqRoot)
	if recRoot.Code != http.StatusOK || !strings.Contains(recRoot.Body.String(), "星链投屏") {
		t.Fatalf("expected embedded index.html, got status=%d", recRoot.Code)
	}
	var adminCookie *http.Cookie
	for _, c := range recRoot.Result().Cookies() {
		if c.Name == AdminCookieName {
			adminCookie = c
		}
	}
	if adminCookie == nil || !adminCookie.HttpOnly || adminCookie.SameSite != http.SameSiteStrictMode {
		t.Fatalf("expected HttpOnly SameSite=Strict qc_admin cookie, got %+v", adminCookie)
	}

	// 1b. Non-loopback GET / does NOT set qc_admin cookie
	remoteRoot := httptest.NewRequest(http.MethodGet, "http://192.168.1.10:18765/", nil)
	remoteRoot.RemoteAddr = "192.168.1.99:50000"
	remoteRootRec := httptest.NewRecorder()
	srv.Handler().ServeHTTP(remoteRootRec, remoteRoot)
	for _, c := range remoteRootRec.Result().Cookies() {
		if c.Name == AdminCookieName {
			t.Fatalf("non-loopback client must NEVER receive qc_admin cookie")
		}
	}

	// 2. GET /api/info NEVER exposes pin (even on loopback!)
	reqLocalInfo := localReq(http.MethodGet, "/api/info", nil)
	recLocalInfo := httptest.NewRecorder()
	srv.Handler().ServeHTTP(recLocalInfo, reqLocalInfo)
	var localInfo map[string]any
	_ = json.Unmarshal(recLocalInfo.Body.Bytes(), &localInfo)
	if localInfo["isLocal"] != true {
		t.Fatalf("expected isLocal=true, got %+v", localInfo)
	}
	if _, hasPin := localInfo["pin"]; hasPin {
		t.Fatalf("/api/info MUST NOT contain pin: %+v", localInfo)
	}
	if _, hasExp := localInfo["pinExpiresAtMs"]; hasExp {
		t.Fatalf("/api/info MUST NOT contain pinExpiresAtMs: %+v", localInfo)
	}

	// 3. GET /api/admin/pin fails without cookie (401), succeeds with qc_admin cookie (200)
	recPinNoAuth := httptest.NewRecorder()
	srv.Handler().ServeHTTP(recPinNoAuth, localReq(http.MethodGet, "/api/admin/pin", nil))
	if recPinNoAuth.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 for /api/admin/pin without cookie, got %d", recPinNoAuth.Code)
	}
	reqAdminPin := localReq(http.MethodGet, "/api/admin/pin", nil)
	reqAdminPin.AddCookie(adminCookie)
	recAdminPin := httptest.NewRecorder()
	srv.Handler().ServeHTTP(recAdminPin, reqAdminPin)
	if recAdminPin.Code != http.StatusOK {
		t.Fatalf("expected 200 for /api/admin/pin with cookie, got %d", recAdminPin.Code)
	}
	var pinResp struct {
		OK  bool   `json:"ok"`
		PIN string `json:"pin"`
	}
	_ = json.Unmarshal(recAdminPin.Body.Bytes(), &pinResp)
	if !pinResp.OK || len(pinResp.PIN) != 6 {
		t.Fatalf("expected 6-digit PIN from /api/admin/pin, got %+v", pinResp)
	}
	pin := pinResp.PIN

	// 4. POST /api/control/toggle security checks:
	// 4a. Non-loopback rejected with 403 (even with spoofed X-Forwarded-For and admin token!)
	reqToggleRemote := httptest.NewRequest(http.MethodPost, "http://192.168.1.10:18765/api/control/toggle", strings.NewReader(`{"enabled":true}`))
	reqToggleRemote.RemoteAddr = "192.168.1.99:50002"
	reqToggleRemote.Header.Set("X-Forwarded-For", "127.0.0.1")
	reqToggleRemote.Header.Set("Content-Type", "application/json")
	reqToggleRemote.Header.Set(AdminTokenHeader, srv.AdminToken())
	recToggleRemote := httptest.NewRecorder()
	srv.Handler().ServeHTTP(recToggleRemote, reqToggleRemote)
	if recToggleRemote.Code != http.StatusForbidden {
		t.Fatalf("expected 403 for remote /api/control/toggle, got %d", recToggleRemote.Code)
	}

	// 4b. Loopback without cookie rejected with 401
	reqToggleNoCookie := localReq(http.MethodPost, "/api/control/toggle", strings.NewReader(`{"enabled":true}`))
	reqToggleNoCookie.Header.Set("Content-Type", "application/json")
	recToggleNoCookie := httptest.NewRecorder()
	srv.Handler().ServeHTTP(recToggleNoCookie, reqToggleNoCookie)
	if recToggleNoCookie.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 for /api/control/toggle without cookie, got %d", recToggleNoCookie.Code)
	}

	// 4c. CSRF simple POST (Content-Type: text/plain) rejected with 415 Unsupported Media Type!
	reqToggleTextPlain := localReq(http.MethodPost, "/api/control/toggle", strings.NewReader(`{"enabled":true}`))
	reqToggleTextPlain.AddCookie(adminCookie)
	reqToggleTextPlain.Header.Set("Content-Type", "text/plain")
	recToggleTextPlain := httptest.NewRecorder()
	srv.Handler().ServeHTTP(recToggleTextPlain, reqToggleTextPlain)
	if recToggleTextPlain.Code != http.StatusUnsupportedMediaType {
		t.Fatalf("expected 415 for text/plain POST to /api/control/toggle, got %d", recToggleTextPlain.Code)
	}

	// 4d. Cross-site Sec-Fetch-Site rejected with 403
	reqToggleCrossSite := localReq(http.MethodPost, "/api/control/toggle", strings.NewReader(`{"enabled":true}`))
	reqToggleCrossSite.AddCookie(adminCookie)
	reqToggleCrossSite.Header.Set("Content-Type", "application/json")
	reqToggleCrossSite.Header.Set("Sec-Fetch-Site", "cross-site")
	recToggleCrossSite := httptest.NewRecorder()
	srv.Handler().ServeHTTP(recToggleCrossSite, reqToggleCrossSite)
	if recToggleCrossSite.Code != http.StatusForbidden {
		t.Fatalf("expected 403 for Sec-Fetch-Site: cross-site, got %d", recToggleCrossSite.Code)
	}

	// 4e. Genuine local loopback POST with qc_admin cookie + application/json succeeds
	reqToggleLocal := localReq(http.MethodPost, "/api/control/toggle", strings.NewReader(`{"enabled":true}`))
	reqToggleLocal.RemoteAddr = "[::1]:50003"
	reqToggleLocal.AddCookie(adminCookie)
	reqToggleLocal.Header.Set("Content-Type", "application/json")
	reqToggleLocal.Header.Set("Sec-Fetch-Site", "same-origin")
	recToggleLocal := httptest.NewRecorder()
	srv.Handler().ServeHTTP(recToggleLocal, reqToggleLocal)
	if recToggleLocal.Code != http.StatusOK || !srv.cfg.Input.Enabled() {
		t.Fatalf("expected loopback admin toggle to succeed, status=%d enabled=%v", recToggleLocal.Code, srv.cfg.Input.Enabled())
	}

	// 5. Pairing flow, one-time PIN & protected endpoints
	pairBody, _ := json.Marshal(protocol.PairRequest{
		ClientID:   "quest-3",
		ClientName: "Meta Quest 3",
		ClientType: protocol.DeviceTypeQuest,
		PIN:        pin,
	})
	reqPair := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18765/api/pair/request", bytes.NewReader(pairBody))
	reqPair.RemoteAddr = "192.168.1.50:40000"
	recPair := httptest.NewRecorder()
	srv.Handler().ServeHTTP(recPair, reqPair)
	if recPair.Code != http.StatusOK {
		t.Fatalf("expected 200 on valid pair, got %d: %s", recPair.Code, recPair.Body.String())
	}
	var pairResp protocol.PairResponse
	_ = json.Unmarshal(recPair.Body.Bytes(), &pairResp)
	if !pairResp.OK || pairResp.SessionToken == "" {
		t.Fatalf("invalid pair response: %+v", pairResp)
	}

	// One-time PIN reused -> 401
	reqReuse := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18765/api/pair/request", bytes.NewReader(pairBody))
	reqReuse.RemoteAddr = "192.168.1.51:40000"
	recReuse := httptest.NewRecorder()
	srv.Handler().ServeHTTP(recReuse, reqReuse)
	if recReuse.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 on one-time PIN reuse, got %d", recReuse.Code)
	}

	// GET /api/apps fails without token, succeeds with X-Cast-Token
	recAppsNoAuth := httptest.NewRecorder()
	srv.Handler().ServeHTTP(recAppsNoAuth, localReq(http.MethodGet, "/api/apps", nil))
	if recAppsNoAuth.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 for /api/apps without token, got %d", recAppsNoAuth.Code)
	}
	reqApps := localReq(http.MethodGet, "/api/apps", nil)
	reqApps.Header.Set("X-Cast-Token", pairResp.SessionToken)
	recApps := httptest.NewRecorder()
	srv.Handler().ServeHTTP(recApps, reqApps)
	if recApps.Code != http.StatusOK || !strings.Contains(recApps.Body.String(), "web.bilibili") {
		t.Fatalf("expected 200 with apps list, got %d: %s", recApps.Code, recApps.Body.String())
	}

	// POST /api/handoff blocks injection URL and allows https URL
	reqEvil := localReq(http.MethodPost, "/api/handoff", strings.NewReader(`{"type":"HANDOFF_OPEN_URL","url":"javascript:alert(1)"}`))
	reqEvil.Header.Set("X-Cast-Token", pairResp.SessionToken)
	recEvil := httptest.NewRecorder()
	srv.Handler().ServeHTTP(recEvil, reqEvil)
	if recEvil.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 for javascript: URL, got %d", recEvil.Code)
	}

	reqGood := localReq(http.MethodPost, "/api/handoff", strings.NewReader(`{"type":"HANDOFF_OPEN_URL","url":"https://www.bilibili.com"}`))
	reqGood.Header.Set("X-Cast-Token", pairResp.SessionToken)
	recGood := httptest.NewRecorder()
	srv.Handler().ServeHTTP(recGood, reqGood)
	if recGood.Code != http.StatusOK || len(*opened) != 1 || (*opened)[0] != "https://www.bilibili.com" {
		t.Fatalf("expected URL open success, code=%d opened=%+v", recGood.Code, *opened)
	}

	// Session revocation via /api/admin/sessions/revoke invalidates token immediately
	reqRevoke := localReq(http.MethodPost, "/api/admin/sessions/revoke", strings.NewReader(`{"token":"`+pairResp.SessionToken+`"}`))
	reqRevoke.AddCookie(adminCookie)
	reqRevoke.Header.Set("Content-Type", "application/json")
	recRevoke := httptest.NewRecorder()
	srv.Handler().ServeHTTP(recRevoke, reqRevoke)
	if recRevoke.Code != http.StatusOK {
		t.Fatalf("expected 200 on session revoke, got %d: %s", recRevoke.Code, recRevoke.Body.String())
	}
	reqAppsAfterRevoke := localReq(http.MethodGet, "/api/apps", nil)
	reqAppsAfterRevoke.Header.Set("X-Cast-Token", pairResp.SessionToken)
	recAppsAfterRevoke := httptest.NewRecorder()
	srv.Handler().ServeHTTP(recAppsAfterRevoke, reqAppsAfterRevoke)
	if recAppsAfterRevoke.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 after session revoke, got %d", recAppsAfterRevoke.Code)
	}
}

func TestHTTPPairRateLimit429AndLocalApprovalFlow(t *testing.T) {
	srv, spy, _ := newTestServer(t)
	srv.cfg.Input.SetEnabled(true)

	// 1. 5 bad PIN attempts -> 429 Too Many Requests with retryAfterMs & PIN rotated
	origPin, _ := srv.cfg.Pairing.CurrentPIN()
	wrong := "000000"
	if origPin == wrong {
		wrong = "111111"
	}
	for i := 0; i < 4; i++ {
		r := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18765/api/pair/request", strings.NewReader(`{"clientId":"bruter","pin":"`+wrong+`"}`))
		r.RemoteAddr = "192.168.1.77:5555"
		rec := httptest.NewRecorder()
		srv.Handler().ServeHTTP(rec, r)
		if rec.Code != http.StatusUnauthorized {
			t.Fatalf("attempt %d: expected 401, got %d", i+1, rec.Code)
		}
	}
	r5 := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18765/api/pair/request", strings.NewReader(`{"clientId":"bruter","pin":"`+wrong+`"}`))
	r5.RemoteAddr = "192.168.1.77:5555"
	rec5 := httptest.NewRecorder()
	srv.Handler().ServeHTTP(rec5, r5)
	if rec5.Code != http.StatusTooManyRequests {
		t.Fatalf("5th attempt: expected 429 Too Many Requests, got %d: %s", rec5.Code, rec5.Body.String())
	}
	newPin, _ := srv.cfg.Pairing.CurrentPIN()
	if newPin == origPin {
		t.Fatalf("expected PIN rotation on 5th failure")
	}

	// 2. Local Approval Flow over HTTP + WS CONTROL_INPUT permission check
	srv2, spy2, _ := newTestServer(t)
	srv2.cfg.Pairing.SetRequireApproval(true)
	srv2.cfg.Pairing.SetApprovalTimeout(4 * time.Second)
	srv2.cfg.Input.SetEnabled(true)
	ts := httptest.NewServer(srv2.Handler())
	defer ts.Close()

	// Helper to pair via HTTP while approving/denying via /api/admin/pair/decide
	pairAndDecide := func(clientName string, approve, grantControl bool) (int, protocol.PairResponse) {
		pin, _ := srv2.cfg.Pairing.CurrentPIN()
		type pairOut struct {
			code int
			resp protocol.PairResponse
		}
		doneCh := make(chan pairOut, 1)
		go func() {
			body, _ := json.Marshal(protocol.PairRequest{
				ClientID:    clientName,
				ClientName:  clientName,
				ClientType:  protocol.DeviceTypeQuest,
				PIN:         pin,
				WantControl: true,
			})
			res, err := http.Post(ts.URL+"/api/pair/request", "application/json", bytes.NewReader(body))
			if err != nil {
				doneCh <- pairOut{code: 0}
				return
			}
			defer res.Body.Close()
			var pr protocol.PairResponse
			_ = json.NewDecoder(res.Body).Decode(&pr)
			doneCh <- pairOut{code: res.StatusCode, resp: pr}
		}()

		// Poll /api/admin/pair/pending
		var reqID string
		deadline := time.Now().Add(2 * time.Second)
		for time.Now().Before(deadline) {
			req, _ := http.NewRequest(http.MethodGet, ts.URL+"/api/admin/pair/pending", nil)
			req.Header.Set(AdminTokenHeader, srv2.AdminToken())
			resp, err := http.DefaultClient.Do(req)
			if err == nil {
				var pResp struct {
					OK      bool                  `json:"ok"`
					Pending []pairing.PendingPair `json:"pending"`
				}
				_ = json.NewDecoder(resp.Body).Decode(&pResp)
				resp.Body.Close()
				if len(pResp.Pending) > 0 {
					reqID = pResp.Pending[0].RequestID
					break
				}
			}
			time.Sleep(20 * time.Millisecond)
		}
		if reqID == "" {
			t.Fatalf("timed out waiting for pending pair request")
		}

		decideBody, _ := json.Marshal(map[string]any{
			"requestId":    reqID,
			"approve":      approve,
			"grantControl": grantControl,
		})
		dReq, _ := http.NewRequest(http.MethodPost, ts.URL+"/api/admin/pair/decide", bytes.NewReader(decideBody))
		dReq.Header.Set(AdminTokenHeader, srv2.AdminToken())
		dReq.Header.Set("Content-Type", "application/json")
		dResp, err := http.DefaultClient.Do(dReq)
		if err != nil || dResp.StatusCode != http.StatusOK {
			t.Fatalf("pair decide failed: err=%v resp=%v", err, dResp)
		}
		dResp.Body.Close()

		out := <-doneCh
		return out.code, out.resp
	}

	// 2a. Approve WITHOUT control -> WS CONTROL_INPUT rejected with FORBIDDEN
	codeA, respA := pairAndDecide("viewer-no-ctrl", true, false)
	if codeA != http.StatusOK || !respA.OK {
		t.Fatalf("expected approve without control to succeed, code=%d resp=%+v", codeA, respA)
	}
	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + "/ws"
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	cA, err := ws.DialWithHeaders(ctx, wsURL, http.Header{"X-Cast-Token": []string{respA.SessionToken}})
	if err != nil {
		t.Fatalf("dial cA: %v", err)
	}
	defer cA.Close()
	_, _, _ = cA.ReadMessage()
	_ = cA.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgControlInput,
		Payload: mustMarshal(protocol.ControlInputPayload{Action: protocol.ActionTap, NX: 0.5, NY: 0.5}),
	})
	errEnv := readUntilEnvelopeType(t, cA, protocol.MsgError, 2*time.Second)
	if !strings.Contains(string(errEnv.Payload), "FORBIDDEN") {
		t.Fatalf("expected FORBIDDEN for CONTROL_INPUT without permission, got %s", string(errEnv.Payload))
	}
	if spy2.count() != 0 {
		t.Fatalf("expected 0 executed inputs, got %d", spy2.count())
	}

	// 2b. Approve WITH control -> WS CONTROL_INPUT executes!
	codeB, respB := pairAndDecide("controller-yes", true, true)
	if codeB != http.StatusOK || !respB.OK {
		t.Fatalf("expected approve with control to succeed, code=%d resp=%+v", codeB, respB)
	}
	cB, err := ws.DialWithHeaders(ctx, wsURL, http.Header{"X-Cast-Token": []string{respB.SessionToken}})
	if err != nil {
		t.Fatalf("dial cB: %v", err)
	}
	defer cB.Close()
	_, _, _ = cB.ReadMessage()
	_ = cB.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgControlInput,
		Payload: mustMarshal(protocol.ControlInputPayload{Action: protocol.ActionTextInput, Text: "ok"}),
	})
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) && spy2.count() == 0 {
		time.Sleep(20 * time.Millisecond)
	}
	if spy2.count() != 1 {
		t.Fatalf("expected 1 executed input after control grant, got %d", spy2.count())
	}

	// 2c. Deny -> 401
	codeC, respC := pairAndDecide("denied-peer", false, false)
	if codeC != http.StatusUnauthorized || respC.OK {
		t.Fatalf("expected 401 on denied pairing, got code=%d resp=%+v", codeC, respC)
	}
	_ = spy
}

func TestWebSocketSecurityOriginAuthGateScopedBroadcastAndPublisherProtection(t *testing.T) {
	srv, _, _ := newTestServer(t)
	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()

	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + "/ws"
	ctx, cancel := context.WithTimeout(context.Background(), 6*time.Second)
	defer cancel()

	// 1. Foreign Origin on WS upgrade is rejected with 403 Forbidden
	if _, err := ws.DialWithHeaders(ctx, wsURL, http.Header{"Origin": []string{"https://evil.com"}}); err == nil || !strings.Contains(err.Error(), "403") {
		t.Fatalf("expected 403 for foreign WS Origin, got err=%v", err)
	}

	// 2. Unauthenticated WS sending STREAM_START is rejected and closed with 1008
	unauth1, err := ws.Dial(ctx, wsURL)
	if err != nil {
		t.Fatalf("dial unauth1: %v", err)
	}
	defer unauth1.Close()
	_, _, _ = unauth1.ReadMessage() // initial STATUS_UPDATE
	_ = unauth1.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgStreamStart,
		Payload: mustMarshal(protocol.StreamStartPayload{Role: protocol.RoleViewer}),
	})
	assertClosedWithCode(t, unauth1, ws.ClosePolicyViolation, 2*time.Second)

	// 3. Unauthenticated WS sending binary frame is closed with 1008
	unauth2, err := ws.Dial(ctx, wsURL)
	if err != nil {
		t.Fatalf("dial unauth2: %v", err)
	}
	defer unauth2.Close()
	_, _, _ = unauth2.ReadMessage()
	_ = unauth2.WriteBinary([]byte("QCF1-unauth-binary-attempt"))
	assertClosedWithCode(t, unauth2, ws.ClosePolicyViolation, 2*time.Second)

	// 4. Unauthenticated WS does NOT receive clipboard or file broadcasts, and times out with 1008
	unauthSilent, err := ws.Dial(ctx, wsURL)
	if err != nil {
		t.Fatalf("dial unauthSilent: %v", err)
	}
	defer unauthSilent.Close()
	_, _, _ = unauthSilent.ReadMessage() // initial STATUS_UPDATE

	// Pair an authenticated publisher & viewer
	pinPub, _ := srv.cfg.Pairing.CurrentPIN()
	pubPair := srv.cfg.Pairing.Pair(protocol.PairRequest{ClientID: "pub-1", ClientName: "Phone", PIN: pinPub})
	pinView, _ := srv.cfg.Pairing.CurrentPIN()
	viewPair := srv.cfg.Pairing.Pair(protocol.PairRequest{ClientID: "view-1", ClientName: "Quest", PIN: pinView})

	pub, err := ws.DialWithHeaders(ctx, wsURL, http.Header{"X-Cast-Token": []string{pubPair.SessionToken}})
	if err != nil {
		t.Fatalf("dial pub: %v", err)
	}
	defer pub.Close()
	_, _, _ = pub.ReadMessage()

	// Broadcast clipboard from authenticated pub -> unauthSilent MUST NOT receive it!
	_ = pub.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgHandoffClipboard,
		Payload: mustMarshal(protocol.HandoffClipboardPayload{Text: "top-secret-password", SourceDevice: "Phone"}),
	})
	// unauthSilent should only receive AUTH_FAIL + 1008 timeout, NEVER HANDOFF_CLIPBOARD
	_ = unauthSilent.SetReadDeadline(time.Now().Add(2 * time.Second))
	sawClose1008 := false
	for {
		op, data, err := unauthSilent.ReadMessage()
		if err != nil {
			var ce *ws.CloseError
			if errors.As(err, &ce) && ce.Code == ws.ClosePolicyViolation {
				sawClose1008 = true
			}
			break
		}
		if op == ws.OpText && strings.Contains(string(data), "top-secret-password") {
			t.Fatalf("SECURITY VIOLATION: unauthenticated WS received clipboard broadcast: %s", string(data))
		}
	}
	if !sawClose1008 {
		t.Fatalf("expected unauthenticated idle WS to be closed with 1008 on auth timeout")
	}

	// 5. Publisher Hijack Protection + WS APPS_LIST
	_ = pub.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgStreamStart,
		Payload: mustMarshal(protocol.StreamStartPayload{Role: protocol.RolePublisher, Codec: "H264", Width: 1280, Height: 720, FPS: 30}),
	})
	_ = readUntilEnvelopeType(t, pub, protocol.MsgStatusUpdate, 2*time.Second)

	// Second paired non-admin client tries to hijack publisher slot -> REJECTED with PUBLISHER_OCCUPIED!
	hijacker, err := ws.DialWithHeaders(ctx, wsURL, http.Header{"X-Cast-Token": []string{viewPair.SessionToken}})
	if err != nil {
		t.Fatalf("dial hijacker: %v", err)
	}
	defer hijacker.Close()
	_, _, _ = hijacker.ReadMessage()
	_ = hijacker.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgStreamStart,
		Payload: mustMarshal(protocol.StreamStartPayload{Role: protocol.RolePublisher, Codec: "JPEG"}),
	})
	hijackErr := readUntilEnvelopeType(t, hijacker, protocol.MsgError, 2*time.Second)
	if !strings.Contains(string(hijackErr.Payload), "PUBLISHER_OCCUPIED") {
		t.Fatalf("expected PUBLISHER_OCCUPIED error on hijack attempt, got %s", string(hijackErr.Payload))
	}

	// APPS_LIST over WS returns apps list for authenticated client
	_ = hijacker.WriteJSON(protocol.WsEnvelope{
		Type:      protocol.MsgAppsList,
		RequestID: "req-apps-1",
	})
	appsEnv := readUntilEnvelopeType(t, hijacker, protocol.MsgAppsList, 2*time.Second)
	if appsEnv.RequestID != "req-apps-1" || !strings.Contains(string(appsEnv.Payload), "web.bilibili") {
		t.Fatalf("unexpected APPS_LIST WS response: %+v %s", appsEnv, string(appsEnv.Payload))
	}

	// Explicit local admin takeover sends STREAM_STOP to old publisher
	localSess := srv.cfg.Pairing.IssueLocalSession("local-admin", "Local PC", "127.0.0.1")
	adminPub, err := ws.DialWithHeaders(ctx, wsURL, http.Header{"X-Cast-Token": []string{localSess.Token}})
	if err != nil {
		t.Fatalf("dial adminPub: %v", err)
	}
	defer adminPub.Close()
	_, _, _ = adminPub.ReadMessage()
	_ = adminPub.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgStreamStart,
		Payload: mustMarshal(protocol.StreamStartPayload{Role: protocol.RolePublisher, Codec: "JPEG"}),
	})
	stopEnv := readUntilEnvelopeType(t, pub, protocol.MsgStreamStop, 2*time.Second)
	if stopEnv.Type != protocol.MsgStreamStop {
		t.Fatalf("expected displaced publisher to receive STREAM_STOP")
	}
}

func TestWebSocketBinaryRelayConfigCacheAndControl(t *testing.T) {
	srv, spy, _ := newTestServer(t)
	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()

	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + "/ws"
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	// Obtain valid session tokens (one for publisher, one for viewer with control)
	pin1, _ := srv.cfg.Pairing.CurrentPIN()
	pubPair := srv.cfg.Pairing.Pair(protocol.PairRequest{ClientID: "pub-1", ClientName: "Phone", PIN: pin1})
	pin2, _ := srv.cfg.Pairing.CurrentPIN()
	viewPair := srv.cfg.Pairing.Pair(protocol.PairRequest{ClientID: "viewer-1", ClientName: "Quest 3", PIN: pin2, WantControl: true})
	if !pubPair.OK || !viewPair.OK {
		t.Fatalf("pair failed: pub=%+v view=%+v", pubPair, viewPair)
	}

	// Connect Publisher (authenticated via AUTH message)
	pub, err := ws.Dial(ctx, wsURL)
	if err != nil {
		t.Fatalf("dial publisher: %v", err)
	}
	defer pub.Close()
	_, _, _ = pub.ReadMessage() // initial STATUS_UPDATE

	_ = pub.WriteJSON(protocol.WsEnvelope{Type: protocol.MsgAuth, Token: pubPair.SessionToken})
	_ = readUntilEnvelopeType(t, pub, protocol.MsgAuthOK, 2*time.Second)

	if err := pub.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgStreamStart,
		Payload: mustMarshal(protocol.StreamStartPayload{Role: protocol.RolePublisher, Codec: "H264", Width: 1280, Height: 720, FPS: 30}),
	}); err != nil {
		t.Fatalf("publisher STREAM_START failed: %v", err)
	}
	_ = readUntilEnvelopeType(t, pub, protocol.MsgStatusUpdate, 2*time.Second)

	// Publisher sends SPS/PPS config frame (flags = 0x02) BEFORE viewer joins
	cfgFrame, err := protocol.EncodeMediaFrame(protocol.MediaFrame{
		FrameType:   protocol.FrameTypeVideo,
		Codec:       protocol.CodecH264,
		Flags:       protocol.FlagConfig,
		TimestampUs: 1000,
		Width:       1280,
		Height:      720,
		Payload:     []byte{0, 0, 0, 1, 0x67, 0x42, 0xE0, 0x1F},
	})
	if err != nil {
		t.Fatalf("encode config frame: %v", err)
	}
	if err := pub.WriteBinary(cfgFrame); err != nil {
		t.Fatalf("send config frame: %v", err)
	}
	time.Sleep(40 * time.Millisecond)

	// Now Viewer connects late (authenticated via X-Cast-Token header) and subscribes as VIEWER
	viewer, err := ws.DialWithHeaders(ctx, wsURL, http.Header{"X-Cast-Token": []string{viewPair.SessionToken}})
	if err != nil {
		t.Fatalf("dial viewer: %v", err)
	}
	defer viewer.Close()
	_, _, _ = viewer.ReadMessage() // initial STATUS_UPDATE

	if err := viewer.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgStreamStart,
		Payload: mustMarshal(protocol.StreamStartPayload{Role: protocol.RoleViewer, Codec: "H264"}),
	}); err != nil {
		t.Fatalf("viewer STREAM_START failed: %v", err)
	}

	// Viewer MUST receive the cached SPS/PPS config frame immediately!
	gotConfig := readUntilBinary(t, viewer, 2*time.Second)
	if !bytes.Equal(gotConfig, cfgFrame) {
		t.Fatalf("viewer did not receive cached config frame: got %x want %x", gotConfig, cfgFrame)
	}

	// Publisher MUST receive REQUEST_KEYFRAME triggered by late-joining viewer!
	pubReq := readUntilEnvelopeType(t, pub, protocol.MsgRequestKeyframe, 2*time.Second)
	if pubReq.Type != protocol.MsgRequestKeyframe {
		t.Fatalf("expected publisher to receive REQUEST_KEYFRAME")
	}

	// Publisher sends IDR video frame -> Viewer receives exact bytes
	idrFrame, _ := protocol.EncodeMediaFrame(protocol.MediaFrame{
		FrameType:   protocol.FrameTypeVideo,
		Codec:       protocol.CodecH264,
		Flags:       protocol.FlagKeyframe,
		TimestampUs: 2000,
		Width:       1280,
		Height:      720,
		Payload:     []byte{0, 0, 0, 1, 0x65, 0x88, 0x84, 0x21},
	})
	if err := pub.WriteBinary(idrFrame); err != nil {
		t.Fatalf("send idr frame: %v", err)
	}
	gotIDR := readUntilBinary(t, viewer, 2*time.Second)
	if !bytes.Equal(gotIDR, idrFrame) {
		t.Fatalf("viewer did not receive relayed IDR frame")
	}

	// Control input while disabled -> CONTROL_DISABLED
	_ = viewer.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgControlInput,
		Payload: mustMarshal(protocol.ControlInputPayload{Action: protocol.ActionTap, NX: 0.5, NY: 0.5}),
	})
	errDisabled := readUntilEnvelopeType(t, viewer, protocol.MsgError, 2*time.Second)
	if !strings.Contains(string(errDisabled.Payload), "CONTROL_DISABLED") {
		t.Fatalf("expected CONTROL_DISABLED error, got %s", string(errDisabled.Payload))
	}

	// Enable local control -> control input executes on spy backend
	srv.cfg.Input.SetEnabled(true)
	_ = viewer.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgControlInput,
		Payload: mustMarshal(protocol.ControlInputPayload{Action: protocol.ActionTextInput, Text: "hello"}),
	})
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) && spy.count() == 0 {
		time.Sleep(20 * time.Millisecond)
	}
	if spy.count() != 1 {
		t.Fatalf("expected spy backend to receive 1 control input, got %d", spy.count())
	}

	// Disabling control via /api/control/toggle strips REMOTE_CONTROL permission across active sessions!
	offReq := localReq(http.MethodPost, "/api/control/toggle", strings.NewReader(`{"enabled":false}`))
	offReq.Header.Set(AdminTokenHeader, srv.AdminToken())
	offReq.Header.Set("Content-Type", "application/json")
	offRec := httptest.NewRecorder()
	srv.Handler().ServeHTTP(offRec, offReq)
	if offRec.Code != http.StatusOK {
		t.Fatalf("expected 200 turning control off, got %d", offRec.Code)
	}
	if srv.cfg.Pairing.HasPermission(viewPair.SessionToken, protocol.CapRemoteControl) {
		t.Fatalf("expected REMOTE_CONTROL permission to be stripped when control is toggled off")
	}

	// Handoff clipboard over WS broadcasts to other authenticated clients
	_ = viewer.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgHandoffClipboard,
		Payload: mustMarshal(protocol.HandoffClipboardPayload{Text: "synced-clip", SourceDevice: "Quest 3"}),
	})
	clipEnv := readUntilEnvelopeType(t, pub, protocol.MsgHandoffClipboard, 2*time.Second)
	if !strings.Contains(string(clipEnv.Payload), "synced-clip") {
		t.Fatalf("expected publisher to receive clipboard broadcast, got %s", string(clipEnv.Payload))
	}
}

func TestMilestone2FileTransferHeaderAuthNoQueryTokenAndWSNotification(t *testing.T) {
	srv, _, _ := newTestServer(t)
	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()

	pin, _ := srv.cfg.Pairing.CurrentPIN()
	pairResp := srv.cfg.Pairing.Pair(protocol.PairRequest{ClientID: "quest-3", ClientName: "客厅 Quest 3", PIN: pin})
	if !pairResp.OK {
		t.Fatalf("pair failed: %s", pairResp.Error)
	}

	// Connect an authenticated WS client to verify HANDOFF_FILE_RECEIVED broadcast
	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + "/ws"
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	client, err := ws.DialWithHeaders(ctx, wsURL, http.Header{"X-Cast-Token": []string{pairResp.SessionToken}})
	if err != nil {
		t.Fatalf("ws dial failed: %v", err)
	}
	defer client.Close()
	_, _, _ = client.ReadMessage() // drain initial STATUS_UPDATE

	// Non-loopback upload without token is rejected with 401
	unauthReq := httptest.NewRequest(http.MethodPost, "http://192.168.1.10:18765/api/files/upload", strings.NewReader("abc"))
	unauthReq.RemoteAddr = "192.168.1.50:4444"
	unauthReq.Header.Set("X-File-Name", "test.apk")
	unauthRec := httptest.NewRecorder()
	srv.Handler().ServeHTTP(unauthRec, unauthReq)
	if unauthRec.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 for unauthenticated remote upload, got %d", unauthRec.Code)
	}

	// Path traversal filename is rejected with 400
	evilReq := httptest.NewRequest(http.MethodPost, "http://192.168.1.10:18765/api/files/upload", strings.NewReader("evil"))
	evilReq.RemoteAddr = "192.168.1.50:4444"
	evilReq.Header.Set("X-Cast-Token", pairResp.SessionToken)
	evilReq.Header.Set("X-File-Name", url.PathEscape("../../evil.exe"))
	evilRec := httptest.NewRecorder()
	srv.Handler().ServeHTTP(evilRec, evilReq)
	if evilRec.Code != http.StatusBadRequest {
		t.Fatalf("expected 400 for path traversal upload, got %d: %s", evilRec.Code, evilRec.Body.String())
	}

	// Valid streaming APK upload via HTTP server triggers WS HANDOFF_FILE_RECEIVED
	payload := []byte("0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ-apk-content")
	wantHash := sha256.Sum256(payload)
	wantHashHex := hex.EncodeToString(wantHash[:])

	upReq, _ := http.NewRequest(http.MethodPost, ts.URL+"/api/files/upload", bytes.NewReader(payload))
	upReq.Header.Set("X-Cast-Token", pairResp.SessionToken)
	upReq.Header.Set("X-File-Name", url.PathEscape("BeatSaber Mod.apk"))
	upReq.Header.Set("X-Source-Device", url.PathEscape("我的电脑"))
	upResp, err := http.DefaultClient.Do(upReq)
	if err != nil {
		t.Fatalf("upload request failed: %v", err)
	}
	defer upResp.Body.Close()
	if upResp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on upload, got %d", upResp.StatusCode)
	}
	var upBody struct {
		OK   bool                       `json:"ok"`
		File protocol.FileTransferEntry `json:"file"`
	}
	if err := json.NewDecoder(upResp.Body).Decode(&upBody); err != nil {
		t.Fatalf("decode upload response: %v", err)
	}
	if !upBody.OK || !upBody.File.IsAPK || upBody.File.FileName != "BeatSaber Mod.apk" || upBody.File.SHA256 != wantHashHex || upBody.File.SourceDevice != "我的电脑" {
		t.Fatalf("unexpected upload response: %+v", upBody)
	}

	// Authenticated WS client MUST receive HANDOFF_FILE_RECEIVED notification
	wsNotify := readUntilEnvelopeType(t, client, protocol.MsgHandoffFileReceived, 2*time.Second)
	var notifiedEntry protocol.FileTransferEntry
	if err := json.Unmarshal(wsNotify.Payload, &notifiedEntry); err != nil || notifiedEntry.FileID != upBody.File.FileID {
		t.Fatalf("unexpected HANDOFF_FILE_RECEIVED payload: %s (err=%v)", string(wsNotify.Payload), err)
	}

	// GET /api/files/download?id=...&token=... (query token) MUST BE REJECTED with 401!
	dlQueryReq := httptest.NewRequest(http.MethodGet, "http://192.168.1.10:18765/api/files/download?id="+url.QueryEscape(upBody.File.FileID)+"&token="+url.QueryEscape(pairResp.SessionToken), nil)
	dlQueryReq.RemoteAddr = "192.168.1.50:4444"
	dlQueryRec := httptest.NewRecorder()
	srv.Handler().ServeHTTP(dlQueryRec, dlQueryReq)
	if dlQueryRec.Code != http.StatusUnauthorized {
		t.Fatalf("expected 401 when passing token in query string, got %d", dlQueryRec.Code)
	}

	// GET /api/files/download?id=... with X-Cast-Token header succeeds (206 Range & 200 full)
	dlReq := httptest.NewRequest(http.MethodGet, "http://192.168.1.10:18765/api/files/download?id="+url.QueryEscape(upBody.File.FileID), nil)
	dlReq.RemoteAddr = "192.168.1.50:4444"
	dlReq.Header.Set("X-Cast-Token", pairResp.SessionToken)
	dlReq.Header.Set("Range", "bytes=0-9")
	dlRec := httptest.NewRecorder()
	srv.Handler().ServeHTTP(dlRec, dlReq)
	if dlRec.Code != http.StatusPartialContent || dlRec.Body.String() != "0123456789" {
		t.Fatalf("expected 206 Partial Content with header token, got code=%d body=%q", dlRec.Code, dlRec.Body.String())
	}

	dlFullReq := httptest.NewRequest(http.MethodGet, "http://192.168.1.10:18765/api/files/download?id="+url.QueryEscape(upBody.File.FileID), nil)
	dlFullReq.RemoteAddr = "192.168.1.50:4444"
	dlFullReq.Header.Set("X-Cast-Token", pairResp.SessionToken)
	dlFullRec := httptest.NewRecorder()
	srv.Handler().ServeHTTP(dlFullRec, dlFullReq)
	if dlFullRec.Code != http.StatusOK || !bytes.Equal(dlFullRec.Body.Bytes(), payload) {
		t.Fatalf("expected 200 full download with header token, got code=%d len=%d", dlFullRec.Code, dlFullRec.Body.Len())
	}

	// DELETE /api/files?id=... removes file
	delReq := httptest.NewRequest(http.MethodDelete, "http://192.168.1.10:18765/api/files?id="+url.QueryEscape(upBody.File.FileID), nil)
	delReq.RemoteAddr = "192.168.1.50:4444"
	delReq.Header.Set("X-Cast-Token", pairResp.SessionToken)
	delRec := httptest.NewRecorder()
	srv.Handler().ServeHTTP(delRec, delReq)
	if delRec.Code != http.StatusOK {
		t.Fatalf("expected 200 on delete, got %d: %s", delRec.Code, delRec.Body.String())
	}
}

func TestMilestone2AudioRelayABRAndDisplayModeHandoff(t *testing.T) {
	srv, _, _ := newTestServer(t)
	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()

	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + "/ws"
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	pin1, _ := srv.cfg.Pairing.CurrentPIN()
	pubPair := srv.cfg.Pairing.Pair(protocol.PairRequest{ClientID: "pub-m2", ClientName: "Phone", PIN: pin1})
	pin2, _ := srv.cfg.Pairing.CurrentPIN()
	viewPair := srv.cfg.Pairing.Pair(protocol.PairRequest{ClientID: "viewer-m2", ClientName: "Web Console", PIN: pin2})

	pub, err := ws.DialWithHeaders(ctx, wsURL, http.Header{"X-Cast-Token": []string{pubPair.SessionToken}})
	if err != nil {
		t.Fatalf("dial pub: %v", err)
	}
	defer pub.Close()
	_, _, _ = pub.ReadMessage()
	_ = pub.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgStreamStart,
		Payload: mustMarshal(protocol.StreamStartPayload{Role: protocol.RolePublisher, Codec: "H264", Width: 1280, Height: 720, FPS: 30, BitrateKbps: 6000, Audio: true}),
	})
	_ = readUntilEnvelopeType(t, pub, protocol.MsgStatusUpdate, 2*time.Second)

	videoCfg, _ := protocol.EncodeMediaFrame(protocol.MediaFrame{
		FrameType:   protocol.FrameTypeVideo,
		Codec:       protocol.CodecH264,
		Flags:       protocol.FlagConfig,
		TimestampUs: 100,
		Width:       1280,
		Height:      720,
		Payload:     []byte{0, 0, 0, 1, 0x67, 0x42, 0xE0, 0x1F},
	})
	audioPCM, _ := protocol.EncodeMediaFrame(protocol.MediaFrame{
		FrameType:   protocol.FrameTypeAudio,
		Codec:       protocol.CodecPCM,
		Flags:       protocol.FlagConfig,
		TimestampUs: 200,
		Width:       480,
		Height:      2,
		Payload:     []byte{0x01, 0x00, 0xFF, 0x7F, 0x00, 0x80, 0x02, 0x00},
	})
	_ = pub.WriteBinary(videoCfg)
	_ = pub.WriteBinary(audioPCM)
	time.Sleep(40 * time.Millisecond)

	viewer, err := ws.DialWithHeaders(ctx, wsURL, http.Header{"X-Cast-Token": []string{viewPair.SessionToken}})
	if err != nil {
		t.Fatalf("dial viewer: %v", err)
	}
	defer viewer.Close()
	_, _, _ = viewer.ReadMessage()
	_ = viewer.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgStreamStart,
		Payload: mustMarshal(protocol.StreamStartPayload{Role: protocol.RoleViewer, Codec: "H264", Audio: true}),
	})

	gotCached := readUntilBinary(t, viewer, 2*time.Second)
	if !bytes.Equal(gotCached, videoCfg) {
		t.Fatalf("late viewer config mismatch: got %x want videoCfg %x", gotCached, videoCfg)
	}

	liveAudio, _ := protocol.EncodeMediaFrame(protocol.MediaFrame{
		FrameType:   protocol.FrameTypeAudio,
		Codec:       protocol.CodecPCM,
		TimestampUs: 300,
		Width:       480,
		Height:      2,
		Payload:     []byte{0x10, 0x20, 0x30, 0x40},
	})
	_ = pub.WriteBinary(liveAudio)
	gotAudio := readUntilBinary(t, viewer, 2*time.Second)
	if !bytes.Equal(gotAudio, liveAudio) {
		t.Fatalf("viewer did not receive relayed PCM audio frame")
	}

	_ = viewer.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgStreamMetrics,
		Payload: mustMarshal(protocol.StreamMetricsPayload{FPS: 18, RTTMs: 210, DroppedFrames: 7, QueueDepth: 9}),
	})

	pubMetrics := readUntilEnvelopeType(t, pub, protocol.MsgStreamMetrics, 2*time.Second)
	if !strings.Contains(string(pubMetrics.Payload), `"droppedFrames":7`) {
		t.Fatalf("publisher did not receive forwarded STREAM_METRICS: %s", string(pubMetrics.Payload))
	}
	pubAdjust := readUntilEnvelopeType(t, pub, protocol.MsgStreamAdjust, 2*time.Second)
	var adjP protocol.StreamAdjustPayload
	if err := json.Unmarshal(pubAdjust.Payload, &adjP); err != nil || adjP.TargetBitrateKbps >= 6000 || adjP.TargetBitrateKbps < protocol.ABRMinBitrateKbps {
		t.Fatalf("unexpected publisher STREAM_ADJUST: %s (err=%v)", string(pubAdjust.Payload), err)
	}
	viewerAdjust := readUntilEnvelopeType(t, viewer, protocol.MsgStreamAdjust, 2*time.Second)
	var adjV protocol.StreamAdjustPayload
	if err := json.Unmarshal(viewerAdjust.Payload, &adjV); err != nil || adjV.TargetBitrateKbps != adjP.TargetBitrateKbps {
		t.Fatalf("viewer STREAM_ADJUST mismatch: got %+v want %+v", adjV, adjP)
	}

	_ = viewer.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgHandoffLaunchApp,
		Payload: mustMarshal(protocol.HandoffLaunchAppPayload{PackageName: "web.bilibili", AppName: "Bilibili", DisplayMode: protocol.DisplayModeVirtualSingleApp}),
	})
	statusEnv := readUntilEnvelopeType(t, viewer, protocol.MsgStatusUpdate, 2*time.Second)
	if !strings.Contains(string(statusEnv.Payload), `"requestedDisplayMode":"VIRTUAL_SINGLE_APP"`) ||
		!strings.Contains(string(statusEnv.Payload), `"effectiveDisplayMode":"MIRROR"`) {
		t.Fatalf("WS HANDOFF_LAUNCH_APP missing display modes: %s", string(statusEnv.Payload))
	}

	httpReq := localReq(http.MethodPost, "/api/handoff", strings.NewReader(`{"type":"HANDOFF_LAUNCH_APP","packageName":"web.bilibili","displayMode":"VIRTUAL_SINGLE_APP"}`))
	httpReq.Header.Set("X-Cast-Token", viewPair.SessionToken)
	httpRec := httptest.NewRecorder()
	srv.Handler().ServeHTTP(httpRec, httpReq)
	if httpRec.Code != http.StatusOK ||
		!strings.Contains(httpRec.Body.String(), `"requestedDisplayMode":"VIRTUAL_SINGLE_APP"`) ||
		!strings.Contains(httpRec.Body.String(), `"effectiveDisplayMode":"MIRROR"`) {
		t.Fatalf("HTTP HANDOFF_LAUNCH_APP missing display modes: code=%d body=%s", httpRec.Code, httpRec.Body.String())
	}
}

func mustMarshal(v any) json.RawMessage {
	b, _ := json.Marshal(v)
	return b
}

func assertClosedWithCode(t *testing.T, c *ws.Conn, wantCode uint16, timeout time.Duration) {
	t.Helper()
	_ = c.SetReadDeadline(time.Now().Add(timeout))
	defer c.SetReadDeadline(time.Time{})
	for {
		_, _, err := c.ReadMessage()
		if err == nil {
			continue
		}
		var ce *ws.CloseError
		if errors.As(err, &ce) && ce.Code == wantCode {
			return
		}
		t.Fatalf("expected WS CloseError code %d, got err=%v", wantCode, err)
	}
}

func readUntilBinary(t *testing.T, c *ws.Conn, timeout time.Duration) []byte {
	t.Helper()
	_ = c.SetReadDeadline(time.Now().Add(timeout))
	defer c.SetReadDeadline(time.Time{})
	for {
		op, data, err := c.ReadMessage()
		if err != nil {
			t.Fatalf("waiting for binary frame failed: %v", err)
		}
		if op == ws.OpBinary {
			return data
		}
	}
}

func readUntilEnvelopeType(t *testing.T, c *ws.Conn, wantType string, timeout time.Duration) protocol.WsEnvelope {
	t.Helper()
	_ = c.SetReadDeadline(time.Now().Add(timeout))
	defer c.SetReadDeadline(time.Time{})
	for {
		op, data, err := c.ReadMessage()
		if err != nil {
			t.Fatalf("waiting for envelope %q failed: %v", wantType, err)
		}
		if op != ws.OpText {
			continue
		}
		var env protocol.WsEnvelope
		if json.Unmarshal(data, &env) == nil && env.Type == wantType {
			return env
		}
	}
}

func TestSlowViewerBackpressureWaitForIDRAndRateLimitedKeyframe(t *testing.T) {
	// Part 1: Deterministic wsClient dual-queue backpressure + Wait-for-IDR + Config/IDR preservation + separate audio queue
	c := newWSClient("test-viewer", nil, "127.0.0.1", true)

	cfgFrame := []byte("CFG-SPS-PPS")
	idrFrame := []byte("IDR-KEYFRAME")
	pFrame := func(tag string) []byte { return []byte("P-" + tag) }

	// Enqueue config + 3 P-frames -> fills videoCh (cap 4) without drops
	if dropped, reqKF := c.enqueueVideo(cfgFrame, true, false); dropped != 0 || reqKF {
		t.Fatalf("config enqueue unexpected: dropped=%d reqKF=%v", dropped, reqKF)
	}
	for i := 1; i <= 3; i++ {
		if dropped, reqKF := c.enqueueVideo(pFrame(string(rune('0'+i))), false, false); dropped != 0 || reqKF {
			t.Fatalf("pFrame %d unexpected: dropped=%d reqKF=%v", i, dropped, reqKF)
		}
	}

	// 4th P-frame overflows videoCh (cap 4):
	// - Must preserve cfgFrame!
	// - Must flush the 3 queued P-frames + drop incoming P-frame (dropped == 4)
	// - Must set waitingForIDR = true and request keyframe!
	dropped, reqKF := c.enqueueVideo(pFrame("4"), false, false)
	if dropped != 4 || !reqKF || !c.isWaitingForIDR() {
		t.Fatalf("expected overflow flush (dropped=4, reqKF=true, waitingForIDR=true), got dropped=%d reqKF=%v waiting=%v",
			dropped, reqKF, c.isWaitingForIDR())
	}

	// Subsequent P-frame while waitingForIDR must be dropped immediately without displacing cfgFrame
	if d2, req2 := c.enqueueVideo(pFrame("5"), false, false); d2 != 1 || !req2 || !c.isWaitingForIDR() {
		t.Fatalf("expected P-frame dropped while waitingForIDR, got dropped=%d reqKF=%v waiting=%v", d2, req2, c.isWaitingForIDR())
	}

	// Audio frames go to separate audioCh (cap 8, drop oldest on overflow) and NEVER affect video waitingForIDR
	for i := 0; i < 10; i++ {
		c.enqueueAudio([]byte{byte(i)})
	}
	if len(c.audioCh) != 8 {
		t.Fatalf("expected audioCh capped at 8, got %d", len(c.audioCh))
	}
	firstAudio := <-c.audioCh
	if firstAudio[0] != 2 {
		t.Fatalf("expected oldest 2 audio frames dropped (first remaining=2), got %d", firstAudio[0])
	}
	if !c.isWaitingForIDR() {
		t.Fatalf("audio enqueue must not clear video waitingForIDR")
	}

	// IDR keyframe arrives: preserved behind cfgFrame and clears waitingForIDR!
	if d3, req3 := c.enqueueVideo(idrFrame, false, true); d3 != 0 || req3 || c.isWaitingForIDR() {
		t.Fatalf("expected IDR to clear waitingForIDR, got dropped=%d reqKF=%v waiting=%v", d3, req3, c.isWaitingForIDR())
	}

	// Drain videoCh and verify order: cfgFrame then idrFrame (zero stale P-frames!)
	item1 := <-c.videoCh
	item2 := <-c.videoCh
	if !bytes.Equal(item1.data, cfgFrame) || !bytes.Equal(item2.data, idrFrame) {
		t.Fatalf("unexpected videoCh order: got [%q, %q], want [%q, %q]", item1.data, item2.data, cfgFrame, idrFrame)
	}

	// Also verify IDR is never silently dropped behind 4 P-frames
	for i := 1; i <= 4; i++ {
		c.enqueueVideo(pFrame(string(rune('A'+i))), false, false)
	}
	dIDR, _ := c.enqueueVideo(idrFrame, false, true)
	if dIDR != 4 || c.isWaitingForIDR() {
		t.Fatalf("expected IDR to evict 4 P-frames and clear waitingForIDR, got dropped=%d waiting=%v", dIDR, c.isWaitingForIDR())
	}
	onlyItem := <-c.videoCh
	if !bytes.Equal(onlyItem.data, idrFrame) {
		t.Fatalf("expected IDR frame in queue, got %q", onlyItem.data)
	}

	// Part 2: End-to-end rate-limited REQUEST_KEYFRAME (at most once per 1s) & server-side drop feeding into ABR
	srv, _, _ := newTestServer(t)
	now := time.Date(2026, 11, 27, 15, 0, 0, 0, time.UTC)
	var clockMu sync.Mutex
	clock := func() time.Time {
		clockMu.Lock()
		defer clockMu.Unlock()
		return now
	}
	srv.nowFn = clock
	srv.cfg.ABR.SetClock(clock)

	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()

	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + "/ws"
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	pin1, _ := srv.cfg.Pairing.CurrentPIN()
	pubPair := srv.cfg.Pairing.Pair(protocol.PairRequest{ClientID: "pub-bp", ClientName: "Pub", PIN: pin1})
	pub, err := ws.DialWithHeaders(ctx, wsURL, http.Header{"X-Cast-Token": []string{pubPair.SessionToken}})
	if err != nil {
		t.Fatalf("dial pub: %v", err)
	}
	defer pub.Close()
	_, _, _ = pub.ReadMessage()
	_ = pub.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgStreamStart,
		Payload: mustMarshal(protocol.StreamStartPayload{Role: protocol.RolePublisher, Codec: "H264", BitrateKbps: 6000}),
	})
	_ = readUntilEnvelopeType(t, pub, protocol.MsgStatusUpdate, 2*time.Second)

	// Register a synthetic stalled viewer whose videoCh is never drained (simulating a blocked TCP socket)
	stalledViewer := newWSClient("stalled-v", nil, "127.0.0.1", true)
	stalledViewer.authenticated = true
	stalledViewer.role = protocol.RoleViewer
	srv.hubMu.Lock()
	srv.clients[stalledViewer] = struct{}{}
	srv.hubMu.Unlock()
	defer func() {
		srv.hubMu.Lock()
		delete(srv.clients, stalledViewer)
		srv.hubMu.Unlock()
	}()

	// Publisher sends 8 P-frames rapidly within 200ms -> triggers overflow + waitingForIDR + server drops
	for i := 0; i < 8; i++ {
		pf, _ := protocol.EncodeMediaFrame(protocol.MediaFrame{
			FrameType:   protocol.FrameTypeVideo,
			Codec:       protocol.CodecH264,
			Flags:       0,
			TimestampUs: int64(1000 + i*16000),
			Width:       1280,
			Height:      720,
			Payload:     []byte{0, 0, 0, 1, 0x41, byte(i)},
		})
		if err := pub.WriteBinary(pf); err != nil {
			t.Fatalf("write p-frame %d: %v", i, err)
		}
	}

	// Publisher MUST receive REQUEST_KEYFRAME (and ABR STREAM_ADJUST from server-side drops!)
	reqEnv := readUntilEnvelopeType(t, pub, protocol.MsgRequestKeyframe, 2*time.Second)
	if !strings.Contains(string(reqEnv.Payload), "viewer_backpressure") {
		t.Fatalf("expected viewer_backpressure REQUEST_KEYFRAME, got %s", string(reqEnv.Payload))
	}
	// Verify no second REQUEST_KEYFRAME was emitted within 1s (rate-limited!)
	extraKF := 0
	_ = pub.SetReadDeadline(time.Now().Add(150 * time.Millisecond))
	for {
		op, data, err := pub.ReadMessage()
		if err != nil {
			break
		}
		if op == ws.OpText {
			var env protocol.WsEnvelope
			if json.Unmarshal(data, &env) == nil && env.Type == protocol.MsgRequestKeyframe {
				extraKF++
			}
		}
	}
	_ = pub.SetReadDeadline(time.Time{})
	if extraKF != 0 {
		t.Fatalf("expected REQUEST_KEYFRAME to be rate-limited to 1/s, got %d extra within 1s", extraKF)
	}
	// Server-side drops must have fed into ABR and lowered bitrate below 6000!
	if srv.cfg.ABR.CurrentBitrateKbps() >= 6000 {
		t.Fatalf("expected server-side queue drops to trigger ABR ramp-down below 6000, got %d", srv.cfg.ABR.CurrentBitrateKbps())
	}

	// Advance clock by 1.2s -> next P-frame while still waitingForIDR is allowed to emit another REQUEST_KEYFRAME
	clockMu.Lock()
	now = now.Add(1200 * time.Millisecond)
	clockMu.Unlock()

	pfNext, _ := protocol.EncodeMediaFrame(protocol.MediaFrame{
		FrameType:   protocol.FrameTypeVideo,
		Codec:       protocol.CodecH264,
		Flags:       0,
		TimestampUs: 999999,
		Width:       1280,
		Height:      720,
		Payload:     []byte{0, 0, 0, 1, 0x41, 0x99},
	})
	_ = pub.WriteBinary(pfNext)
	_ = readUntilEnvelopeType(t, pub, protocol.MsgRequestKeyframe, 2*time.Second)
}

func TestHeartbeatIdleTimeoutCleansUpDeadPublisher(t *testing.T) {
	spy := &spyInputBackend{}
	fileStore, err := files.NewStore(t.TempDir(), 1024*1024)
	if err != nil {
		t.Fatalf("new store: %v", err)
	}
	srv := New(Config{
		DeviceID:       "pc-hb-test",
		DeviceName:     "HB Test PC",
		HTTPPort:       18765,
		LanIPFunc:      func() string { return "127.0.0.1" },
		WSAuthTimeout:  500 * time.Millisecond,
		WSReadTimeout:  160 * time.Millisecond,
		WSPingInterval: 45 * time.Millisecond,
		Pairing:        pairing.NewManager(10*time.Minute, 2*time.Hour),
		Input:          input.NewController(spy),
		Handoff:        handoff.NewManager(nil, handoff.NewMemoryClipboard()),
		Files:          fileStore,
	})
	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()

	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + "/ws"
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	pin1, _ := srv.cfg.Pairing.CurrentPIN()
	pubPair := srv.cfg.Pairing.Pair(protocol.PairRequest{ClientID: "dead-pub", ClientName: "Dead Quest", PIN: pin1})
	pin2, _ := srv.cfg.Pairing.CurrentPIN()
	viewPair := srv.cfg.Pairing.Pair(protocol.PairRequest{ClientID: "live-viewer", ClientName: "Live Viewer", PIN: pin2})

	// Connect publisher and start streaming
	pub, err := ws.DialWithHeaders(ctx, wsURL, http.Header{"X-Cast-Token": []string{pubPair.SessionToken}})
	if err != nil {
		t.Fatalf("dial pub: %v", err)
	}
	defer pub.Close()
	_, _, _ = pub.ReadMessage()
	_ = pub.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgStreamStart,
		Payload: mustMarshal(protocol.StreamStartPayload{Role: protocol.RolePublisher, Codec: "H264"}),
	})
	_ = readUntilEnvelopeType(t, pub, protocol.MsgStatusUpdate, 2*time.Second)

	// Connect active viewer (keeps calling ReadMessage -> automatically answers server Pings with Pongs!)
	viewer, err := ws.DialWithHeaders(ctx, wsURL, http.Header{"X-Cast-Token": []string{viewPair.SessionToken}})
	if err != nil {
		t.Fatalf("dial viewer: %v", err)
	}
	defer viewer.Close()
	_, _, _ = viewer.ReadMessage()
	_ = viewer.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgStreamStart,
		Payload: mustMarshal(protocol.StreamStartPayload{Role: protocol.RoleViewer, Codec: "H264"}),
	})

	// Now pub stops reading AND writing completely (simulating a sleeping/crashed Quest headset).
	// Viewer keeps reading and MUST stay alive via Pong while receiving STATUS_UPDATE streaming:false!
	_ = viewer.SetReadDeadline(time.Now().Add(2 * time.Second))
	sawStreamEnded := false
	for {
		op, data, err := viewer.ReadMessage()
		if err != nil {
			t.Fatalf("live viewer should stay alive via Pong while waiting for dead publisher cleanup, got err=%v", err)
		}
		if op == ws.OpText {
			var env protocol.WsEnvelope
			if json.Unmarshal(data, &env) == nil && env.Type == protocol.MsgStatusUpdate {
				if strings.Contains(string(env.Payload), `"streaming":false`) &&
					strings.Contains(string(env.Payload), `"publisherCount":0`) {
					sawStreamEnded = true
					break
				}
			}
		}
	}
	if !sawStreamEnded {
		t.Fatalf("expected live viewer to receive STATUS_UPDATE with streaming:false after dead publisher timeout")
	}

	streaming, pubs, _, _ := srv.hubCounts()
	if streaming || pubs != 0 {
		t.Fatalf("expected dead publisher cleaned up, got streaming=%v pubs=%d", streaming, pubs)
	}
}

func TestPreAuthPayloadLimitAndMaxWSConnections(t *testing.T) {
	spy := &spyInputBackend{}
	fileStore, err := files.NewStore(t.TempDir(), 1024*1024)
	if err != nil {
		t.Fatalf("new store: %v", err)
	}
	srv := New(Config{
		DeviceID:         "pc-limits-test",
		DeviceName:       "Limits PC",
		HTTPPort:         18765,
		LanIPFunc:        func() string { return "127.0.0.1" },
		WSAuthTimeout:    2 * time.Second,
		MaxWSConnections: 3,
		MaxWSPerIP:       2,
		Pairing:          pairing.NewManager(10*time.Minute, 2*time.Hour),
		Input:            input.NewController(spy),
		Handoff:          handoff.NewManager(nil, handoff.NewMemoryClipboard()),
		Files:            fileStore,
	})
	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()

	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + "/ws"
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	// 1. Pre-auth client sending > 64 KiB frame is immediately rejected/closed (before allocating payload)
	unauth, err := ws.Dial(ctx, wsURL)
	if err != nil {
		t.Fatalf("dial unauth: %v", err)
	}
	defer unauth.Close()
	_, _, _ = unauth.ReadMessage() // initial STATUS_UPDATE
	oversized := bytes.Repeat([]byte("X"), 70*1024)
	_ = unauth.WriteText(oversized)
	_ = unauth.SetReadDeadline(time.Now().Add(2 * time.Second))
	_, _, rejectErr := unauth.ReadMessage()
	if rejectErr == nil {
		t.Fatalf("expected oversized pre-auth frame (>64 KiB) to close connection")
	}
	var ce *ws.CloseError
	if errors.As(rejectErr, &ce) && ce.Code != ws.CloseMessageTooBig {
		t.Fatalf("expected CloseMessageTooBig (1009) or connection reset, got close code %d", ce.Code)
	}
	_ = unauth.Close()

	// Wait briefly for server to release unauth's connection slot
	deadline := time.Now().Add(1 * time.Second)
	for time.Now().Before(deadline) {
		srv.hubMu.RLock()
		n := srv.wsTotal
		srv.hubMu.RUnlock()
		if n == 0 {
			break
		}
		time.Sleep(15 * time.Millisecond)
	}

	// 2. MaxWSPerIP = 2: two connections succeed, 3rd gets 503 Service Unavailable
	pin1, _ := srv.cfg.Pairing.CurrentPIN()
	p1 := srv.cfg.Pairing.Pair(protocol.PairRequest{ClientID: "c1", ClientName: "C1", PIN: pin1})
	pin2, _ := srv.cfg.Pairing.CurrentPIN()
	p2 := srv.cfg.Pairing.Pair(protocol.PairRequest{ClientID: "c2", ClientName: "C2", PIN: pin2})

	c1, err := ws.DialWithHeaders(ctx, wsURL, http.Header{"X-Cast-Token": []string{p1.SessionToken}})
	if err != nil {
		t.Fatalf("dial c1: %v", err)
	}
	defer c1.Close()
	_, _, _ = c1.ReadMessage()

	c2, err := ws.DialWithHeaders(ctx, wsURL, http.Header{"X-Cast-Token": []string{p2.SessionToken}})
	if err != nil {
		t.Fatalf("dial c2: %v", err)
	}
	defer c2.Close()
	_, _, _ = c2.ReadMessage()

	if _, err := ws.DialWithHeaders(ctx, wsURL, http.Header{"X-Cast-Token": []string{p2.SessionToken}}); err == nil || !strings.Contains(err.Error(), "503") {
		t.Fatalf("expected 503 Service Unavailable on 3rd WS connection from same IP, got err=%v", err)
	}

	// 3. Authenticated PUBLISHER CAN send > 64 KiB QCF1 binary frame, relayed to VIEWER
	_ = c1.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgStreamStart,
		Payload: mustMarshal(protocol.StreamStartPayload{Role: protocol.RolePublisher, Codec: "H264"}),
	})
	_ = readUntilEnvelopeType(t, c1, protocol.MsgStatusUpdate, 2*time.Second)

	_ = c2.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgStreamStart,
		Payload: mustMarshal(protocol.StreamStartPayload{Role: protocol.RoleViewer, Codec: "H264"}),
	})
	_ = readUntilEnvelopeType(t, c2, protocol.MsgStatusUpdate, 2*time.Second)

	bigFrame, err := protocol.EncodeMediaFrame(protocol.MediaFrame{
		FrameType:   protocol.FrameTypeVideo,
		Codec:       protocol.CodecH264,
		Flags:       protocol.FlagKeyframe,
		TimestampUs: 5000,
		Width:       1920,
		Height:      1080,
		Payload:     bytes.Repeat([]byte{0x65}, 80*1024),
	})
	if err != nil {
		t.Fatalf("encode big frame: %v", err)
	}
	if err := c1.WriteBinary(bigFrame); err != nil {
		t.Fatalf("publisher send 80KB frame failed: %v", err)
	}
	gotBig := readUntilBinary(t, c2, 2*time.Second)
	if len(gotBig) != len(bigFrame) {
		t.Fatalf("viewer received len=%d, want %d", len(gotBig), len(bigFrame))
	}
}

type blockingControlBackend struct {
	mu            sync.Mutex
	events        []protocol.ControlInputPayload
	longPressHit  chan struct{}
	longPressFree chan struct{}
}

func (b *blockingControlBackend) Execute(ev protocol.ControlInputPayload) error {
	b.mu.Lock()
	b.events = append(b.events, ev)
	b.mu.Unlock()
	if ev.Action == protocol.ActionLongPress {
		select {
		case b.longPressHit <- struct{}{}:
		default:
		}
		<-b.longPressFree
	}
	return nil
}

func (b *blockingControlBackend) snapshot() []protocol.ControlInputPayload {
	b.mu.Lock()
	defer b.mu.Unlock()
	cp := make([]protocol.ControlInputPayload, len(b.events))
	copy(cp, b.events)
	return cp
}

func TestNonBlockingControlWorkerTextCapAndPressedButtonRelease(t *testing.T) {
	backend := &blockingControlBackend{
		longPressHit:  make(chan struct{}, 1),
		longPressFree: make(chan struct{}),
	}
	ctrl := input.NewController(backend)
	ctrl.SetEnabled(true)

	fileStore, err := files.NewStore(t.TempDir(), 1024*1024)
	if err != nil {
		t.Fatalf("new store: %v", err)
	}
	srv := New(Config{
		DeviceID:      "pc-ctrl-test",
		DeviceName:    "Ctrl Test PC",
		HTTPPort:      18765,
		LanIPFunc:     func() string { return "127.0.0.1" },
		WSAuthTimeout: 2 * time.Second,
		Pairing:       pairing.NewManager(10*time.Minute, 2*time.Hour),
		Input:         ctrl,
		Handoff:       handoff.NewManager(nil, handoff.NewMemoryClipboard()),
		Files:         fileStore,
	})
	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()

	pin, _ := srv.cfg.Pairing.CurrentPIN()
	pairResp := srv.cfg.Pairing.Pair(protocol.PairRequest{
		ClientID:    "ctrl-client",
		ClientName:  "Quest Controller",
		PIN:         pin,
		WantControl: true,
	})
	if !pairResp.OK {
		t.Fatalf("pair failed: %+v", pairResp)
	}

	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + "/ws"
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	c, err := ws.DialWithHeaders(ctx, wsURL, http.Header{"X-Cast-Token": []string{pairResp.SessionToken}})
	if err != nil {
		t.Fatalf("dial ctrl client: %v", err)
	}
	_, _, _ = c.ReadMessage() // initial STATUS_UPDATE

	// 1. Send blocking LONG_PRESS, confirm worker entered Execute
	_ = c.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgControlInput,
		Payload: mustMarshal(protocol.ControlInputPayload{Action: protocol.ActionLongPress, NX: 0.5, NY: 0.5, DurationMs: 1000}),
	})
	select {
	case <-backend.longPressHit:
	case <-time.After(2 * time.Second):
		t.Fatalf("timed out waiting for LONG_PRESS to start on control worker")
	}

	// 2. While LONG_PRESS is STILL blocked, WS read loop MUST still respond immediately to APPS_LIST!
	_ = c.WriteJSON(protocol.WsEnvelope{Type: protocol.MsgAppsList, RequestID: "nonblock-1"})
	appsEnv := readUntilEnvelopeType(t, c, protocol.MsgAppsList, 1*time.Second)
	if appsEnv.RequestID != "nonblock-1" {
		t.Fatalf("expected nonblock-1 APPS_LIST while LONG_PRESS blocked, got %+v", appsEnv)
	}

	// 3. TEXT_INPUT > 4096 bytes is immediately rejected with ERROR (TEXT_TOO_LONG)
	_ = c.WriteJSON(protocol.WsEnvelope{
		Type:      protocol.MsgControlInput,
		RequestID: "too-long-1",
		Payload:   mustMarshal(protocol.ControlInputPayload{Action: protocol.ActionTextInput, Text: strings.Repeat("a", MaxControlTextBytes+1)}),
	})
	errEnv := readUntilEnvelopeType(t, c, protocol.MsgError, 1*time.Second)
	if !strings.Contains(string(errEnv.Payload), "TEXT_TOO_LONG") {
		t.Fatalf("expected TEXT_TOO_LONG error for >4096B text, got %s", string(errEnv.Payload))
	}

	// Release LONG_PRESS so queued pointer events execute
	close(backend.longPressFree)

	// 4. Press LEFT & RIGHT mouse buttons, then disconnect -> server MUST auto-release both!
	_ = c.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgControlInput,
		Payload: mustMarshal(protocol.ControlInputPayload{Action: protocol.ActionPointerDown, Button: protocol.ButtonLeft, NX: 0.3, NY: 0.3}),
	})
	_ = c.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgControlInput,
		Payload: mustMarshal(protocol.ControlInputPayload{Action: protocol.ActionPointerDown, Button: protocol.ButtonRight, NX: 0.3, NY: 0.3}),
	})

	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) && len(ctrl.PressedButtons()) < 2 {
		time.Sleep(15 * time.Millisecond)
	}
	if len(ctrl.PressedButtons()) != 2 {
		t.Fatalf("expected 2 pressed buttons before disconnect, got %+v", ctrl.PressedButtons())
	}

	// Disconnect client abruptly without sending POINTER_UP
	_ = c.Close()

	deadline = time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) && len(ctrl.PressedButtons()) > 0 {
		time.Sleep(15 * time.Millisecond)
	}
	if len(ctrl.PressedButtons()) != 0 {
		t.Fatalf("expected all pressed buttons released on disconnect, still have %+v", ctrl.PressedButtons())
	}

	releasedLeft, releasedRight := false, false
	for _, ev := range backend.snapshot() {
		if ev.Action == protocol.ActionPointerUp && ev.Button == protocol.ButtonLeft {
			releasedLeft = true
		}
		if ev.Action == protocol.ActionPointerUp && ev.Button == protocol.ButtonRight {
			releasedRight = true
		}
	}
	if !releasedLeft || !releasedRight {
		t.Fatalf("expected synthesized POINTER_UP for LEFT and RIGHT on disconnect, events=%+v", backend.snapshot())
	}
}

func TestPerViewerWindowedWorstCaseABR(t *testing.T) {
	srv, _, _ := newTestServer(t)
	now := time.Date(2026, 11, 27, 16, 0, 0, 0, time.UTC)
	var clockMu sync.Mutex
	clock := func() time.Time {
		clockMu.Lock()
		defer clockMu.Unlock()
		return now
	}
	srv.nowFn = clock
	srv.cfg.ABR.SetClock(clock)

	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()
	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + "/ws"
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	pair := func(id string) string {
		pin, _ := srv.cfg.Pairing.CurrentPIN()
		return srv.cfg.Pairing.Pair(protocol.PairRequest{ClientID: id, ClientName: id, PIN: pin}).SessionToken
	}

	pub, err := ws.DialWithHeaders(ctx, wsURL, http.Header{"X-Cast-Token": []string{pair("pub-abr")}})
	if err != nil {
		t.Fatalf("dial pub: %v", err)
	}
	defer pub.Close()
	_, _, _ = pub.ReadMessage()
	_ = pub.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgStreamStart,
		Payload: mustMarshal(protocol.StreamStartPayload{Role: protocol.RolePublisher, Codec: "H264", BitrateKbps: 6000}),
	})
	_ = readUntilEnvelopeType(t, pub, protocol.MsgStatusUpdate, 2*time.Second)

	vBad, err := ws.DialWithHeaders(ctx, wsURL, http.Header{"X-Cast-Token": []string{pair("v-bad")}})
	if err != nil {
		t.Fatalf("dial vBad: %v", err)
	}
	defer vBad.Close()
	_, _, _ = vBad.ReadMessage()
	_ = vBad.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgStreamStart,
		Payload: mustMarshal(protocol.StreamStartPayload{Role: protocol.RoleViewer, Codec: "H264"}),
	})
	_ = readUntilEnvelopeType(t, vBad, protocol.MsgStatusUpdate, 2*time.Second)

	vGood, err := ws.DialWithHeaders(ctx, wsURL, http.Header{"X-Cast-Token": []string{pair("v-good")}})
	if err != nil {
		t.Fatalf("dial vGood: %v", err)
	}
	defer vGood.Close()
	_, _, _ = vGood.ReadMessage()
	_ = vGood.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgStreamStart,
		Payload: mustMarshal(protocol.StreamStartPayload{Role: protocol.RoleViewer, Codec: "H264"}),
	})
	_ = readUntilEnvelopeType(t, vGood, protocol.MsgStatusUpdate, 2*time.Second)

	// 1. Struggling viewer reports severe congestion -> ABR ramps down from 6000 -> 4500
	_ = vBad.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgStreamMetrics,
		Payload: mustMarshal(protocol.StreamMetricsPayload{FPS: 15, RTTMs: 220, DroppedFrames: 7, QueueDepth: 9}),
	})
	adj1 := readUntilEnvelopeType(t, pub, protocol.MsgStreamAdjust, 2*time.Second)
	var a1 protocol.StreamAdjustPayload
	_ = json.Unmarshal(adj1.Payload, &a1)
	if a1.TargetBitrateKbps >= 6000 {
		t.Fatalf("expected ramp-down from 6000, got %+v", a1)
	}
	afterDrop := a1.TargetBitrateKbps

	// 2. Advance 3s (still within 6s sliding window): healthy viewer sends repeated perfect metrics ->
	//    worst-case aggregation MUST retain vBad's congestion and NOT ramp bitrate back up!
	clockMu.Lock()
	now = now.Add(3 * time.Second)
	clockMu.Unlock()

	for i := 0; i < 3; i++ {
		_ = vGood.WriteJSON(protocol.WsEnvelope{
			Type:    protocol.MsgStreamMetrics,
			Payload: mustMarshal(protocol.StreamMetricsPayload{FPS: 60, RTTMs: 8, DroppedFrames: 0, QueueDepth: 0}),
		})
		_ = readUntilEnvelopeType(t, pub, protocol.MsgStreamMetrics, 2*time.Second)
	}
	beforeRecovery := srv.cfg.ABR.CurrentBitrateKbps()
	if beforeRecovery > afterDrop {
		t.Fatalf("healthy viewer MUST NOT override struggling viewer inside 6s window: bitrate=%d > afterDrop=%d", beforeRecovery, afterDrop)
	}

	// 3. Struggling viewer disconnects, advance past 6s upCooldown -> healthy viewer now recovers bitrate!
	_ = vBad.Close()
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		_, _, viewers, _ := srv.hubCounts()
		if viewers == 1 {
			break
		}
		time.Sleep(15 * time.Millisecond)
	}

	clockMu.Lock()
	now = now.Add(7 * time.Second)
	clockMu.Unlock()

	for i := 0; i < 2; i++ {
		_ = vGood.WriteJSON(protocol.WsEnvelope{
			Type:    protocol.MsgStreamMetrics,
			Payload: mustMarshal(protocol.StreamMetricsPayload{FPS: 60, RTTMs: 8, DroppedFrames: 0, QueueDepth: 0}),
		})
	}
	// Drain any earlier ramp-down STREAM_ADJUST emitted during Step 2 until network_recovery arrives.
	_ = pub.SetReadDeadline(time.Now().Add(2 * time.Second))
	var aUp protocol.StreamAdjustPayload
	for {
		op, data, err := pub.ReadMessage()
		if err != nil {
			t.Fatalf("waiting for network_recovery STREAM_ADJUST failed: %v", err)
		}
		if op != ws.OpText {
			continue
		}
		var env protocol.WsEnvelope
		if json.Unmarshal(data, &env) == nil && env.Type == protocol.MsgStreamAdjust {
			var cand protocol.StreamAdjustPayload
			if json.Unmarshal(env.Payload, &cand) == nil && cand.Reason == "network_recovery" {
				aUp = cand
				break
			}
		}
	}
	_ = pub.SetReadDeadline(time.Time{})
	if aUp.TargetBitrateKbps <= beforeRecovery {
		t.Fatalf("expected bitrate recovery above %d after struggling viewer left, got %+v", beforeRecovery, aUp)
	}
}

func TestRound4EndpointsSettingsDevicesUpdateLogsAndSystem(t *testing.T) {
	cfgDir := t.TempDir()
	st, err := settings.NewStore(cfgDir, "Initial PC")
	if err != nil {
		t.Fatalf("new settings store: %v", err)
	}
	pm := pairing.NewManager(10*time.Minute, 2*time.Hour)
	if err := pm.EnableTrustedPersistence(cfgDir); err != nil {
		t.Fatalf("enable trusted persistence: %v", err)
	}
	fileStore, err := files.NewStore(t.TempDir(), 1024*1024)
	if err != nil {
		t.Fatalf("new file store: %v", err)
	}
	diagLog := diag.NewLogger(100)
	diagLog.Logf("boot ok secret token=qc_tok_secret123456 cookie=qc_admin=topsecret pin=492817")

	var autoStartCalls []bool
	srv := New(Config{
		DeviceID:       "pc-r4-test",
		DeviceName:     "Initial PC",
		HTTPPort:       18765,
		DiscoveryPort:  18766,
		LanIPFunc:      func() string { return "192.168.1.20" },
		WSAuthTimeout:  2 * time.Second,
		Pairing:        pm,
		Input:          input.NewController(&spyInputBackend{}),
		Handoff:        handoff.NewManager(nil, handoff.NewMemoryClipboard()),
		Files:          fileStore,
		ABR:            protocol.NewAdaptiveBitrateController(6000),
		Settings:       st,
		DiagLogger:     diagLog,
		TrayActive:     true,
		SingleInstance: true,
		ExecutablePath: `C:\QuestLinkCast\questcast-desktop.exe`,
		OnAutoStartChange: func(enabled bool) error {
			autoStartCalls = append(autoStartCalls, enabled)
			return nil
		},
		WebFS: web.Assets,
	})
	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()

	adminDo := func(method, path, body string) *http.Response {
		var rdr *strings.Reader
		if body != "" {
			rdr = strings.NewReader(body)
		} else {
			rdr = strings.NewReader("")
		}
		req, _ := http.NewRequest(method, ts.URL+path, rdr)
		req.Header.Set(AdminTokenHeader, srv.AdminToken())
		if method == http.MethodPost {
			req.Header.Set("Content-Type", "application/json")
		}
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatalf("%s %s failed: %v", method, path, err)
		}
		return resp
	}

	// 1. Public GET /api/about (MIT license, no fake github.com/questlinkcast URL, honest log feedback)
	aboutResp, err := http.Get(ts.URL + "/api/about")
	if err != nil || aboutResp.StatusCode != http.StatusOK {
		t.Fatalf("GET /api/about failed: err=%v resp=%v", err, aboutResp)
	}
	var aboutRaw bytes.Buffer
	_, _ = aboutRaw.ReadFrom(aboutResp.Body)
	aboutResp.Body.Close()
	if strings.Contains(aboutRaw.String(), "github.com/questlinkcast") {
		t.Fatalf("/api/about must NOT contain fake github.com/questlinkcast URL: %s", aboutRaw.String())
	}
	var aboutBody map[string]any
	_ = json.Unmarshal(aboutRaw.Bytes(), &aboutBody)
	if aboutBody["ok"] != true || aboutBody["version"] == "" || aboutBody["privacyPolicy"] == "" || aboutBody["license"] != "MIT" || aboutBody["feedbackText"] != "导出本地日志后发给开发者" {
		t.Fatalf("unexpected /api/about payload: %+v", aboutBody)
	}

	// 2. GET /api/admin/logs/export requires admin & redacts secrets
	unauthLogs, _ := http.Get(ts.URL + "/api/admin/logs/export")
	if unauthLogs.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 for unauth /api/admin/logs/export, got %d", unauthLogs.StatusCode)
	}
	unauthLogs.Body.Close()

	logsResp := adminDo(http.MethodGet, "/api/admin/logs/export", "")
	if logsResp.StatusCode != http.StatusOK || !strings.Contains(logsResp.Header.Get("Content-Disposition"), "questcast-desktop-logs.txt") {
		t.Fatalf("unexpected logs export response: code=%d disp=%q", logsResp.StatusCode, logsResp.Header.Get("Content-Disposition"))
	}
	var logsBuf bytes.Buffer
	_, _ = logsBuf.ReadFrom(logsResp.Body)
	logsResp.Body.Close()
	logsText := logsBuf.String()
	for _, secret := range []string{"secret123456", "topsecret", "492817"} {
		if strings.Contains(logsText, secret) {
			t.Fatalf("exported logs leaked secret %q:\n%s", secret, logsText)
		}
	}

	// 3. GET & POST /api/admin/settings updates live deviceName + autostart + persistence
	setResp := adminDo(http.MethodPost, "/api/admin/settings", `{"deviceName":"Studio Quest Hub","qualityPreset":"1080P_60","codecMode":"JPEG","autoStart":true,"language":"en","onboardingCompleted":true}`)
	if setResp.StatusCode != http.StatusOK {
		t.Fatalf("POST /api/admin/settings failed: %d", setResp.StatusCode)
	}
	setResp.Body.Close()
	if len(autoStartCalls) != 1 || !autoStartCalls[0] {
		t.Fatalf("expected OnAutoStartChange(true), got %+v", autoStartCalls)
	}
	if srv.getDeviceName() != "Studio Quest Hub" {
		t.Fatalf("expected live deviceName updated, got %q", srv.getDeviceName())
	}
	if st.Get().Language != settings.LangEN || !st.Get().OnboardingCompleted {
		t.Fatalf("settings not persisted: %+v", st.Get())
	}

	// 4. Trusted devices: pair, list, rename, untrust -> disconnects active WS with 1008!
	pin1, _ := pm.CurrentPIN()
	pairRes := pm.PairWithContext(context.Background(), protocol.PairRequest{
		ClientID:   "quest-bedroom",
		ClientName: "Quest 3",
		ClientType: protocol.DeviceTypeQuest,
		PIN:        pin1,
	}, "192.168.1.55")
	if !pairRes.OK {
		t.Fatalf("pair failed: %+v", pairRes)
	}

	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + "/ws"
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	qConn, err := ws.DialWithHeaders(ctx, wsURL, http.Header{"X-Cast-Token": []string{pairRes.SessionToken}})
	if err != nil {
		t.Fatalf("dial quest ws: %v", err)
	}
	defer qConn.Close()
	_, _, _ = qConn.ReadMessage() // initial STATUS_UPDATE

	devResp := adminDo(http.MethodGet, "/api/admin/devices", "")
	var devList struct {
		OK      bool                    `json:"ok"`
		Devices []pairing.TrustedDevice `json:"devices"`
	}
	_ = json.NewDecoder(devResp.Body).Decode(&devList)
	devResp.Body.Close()
	if !devList.OK || len(devList.Devices) != 1 || devList.Devices[0].DeviceID != "quest-bedroom" {
		t.Fatalf("unexpected /api/admin/devices: %+v", devList)
	}

	renResp := adminDo(http.MethodPost, "/api/admin/devices/rename", `{"deviceId":"quest-bedroom","customName":"卧室 Quest 3"}`)
	if renResp.StatusCode != http.StatusOK {
		t.Fatalf("rename failed: %d", renResp.StatusCode)
	}
	renResp.Body.Close()
	if got := pm.ListTrustedDevices()[0].CustomName; got != "卧室 Quest 3" {
		t.Fatalf("expected customName updated, got %q", got)
	}

	untrustResp := adminDo(http.MethodPost, "/api/admin/devices/untrust", `{"deviceId":"quest-bedroom"}`)
	if untrustResp.StatusCode != http.StatusOK {
		t.Fatalf("untrust failed: %d", untrustResp.StatusCode)
	}
	untrustResp.Body.Close()
	assertClosedWithCode(t, qConn, ws.ClosePolicyViolation, 2*time.Second)

	// 5. Update check: MUST ignore arbitrary ?url= query param (SSRF defense) and use only persisted settings!
	updEvilQuery := adminDo(http.MethodGet, "/api/admin/update/check?url="+url.QueryEscape("https://evil.com/version.json"), "")
	var evilBody map[string]any
	_ = json.NewDecoder(updEvilQuery.Body).Decode(&evilBody)
	updEvilQuery.Body.Close()
	if updEvilQuery.StatusCode != http.StatusOK || evilBody["configured"] != false || evilBody["updateAvailable"] != false {
		t.Fatalf("expected ?url= to be ignored when settings has no manifest URL, got code=%d body=%+v", updEvilQuery.StatusCode, evilBody)
	}

	mockUpdateSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"desktop":{"versionName":"9.9.9","buildNumber":999,"releaseNotes":"Major release","downloadUrl":"https://example.com/q.exe","sha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","mandatory":false}}`))
	}))
	defer mockUpdateSrv.Close()

	// Persist loopback manifest URL in settings, then request with malicious ?url= -> must still use persisted URL!
	saveUpd := adminDo(http.MethodPost, "/api/admin/settings", `{"updateManifestUrl":"`+mockUpdateSrv.URL+`"}`)
	if saveUpd.StatusCode != http.StatusOK {
		t.Fatalf("saving updateManifestUrl failed: %d", saveUpd.StatusCode)
	}
	saveUpd.Body.Close()

	updAvail := adminDo(http.MethodGet, "/api/admin/update/check?url="+url.QueryEscape("https://evil.com/version.json"), "")
	var updBody map[string]any
	_ = json.NewDecoder(updAvail.Body).Decode(&updBody)
	updAvail.Body.Close()
	if updAvail.StatusCode != http.StatusOK || updBody["updateAvailable"] != true {
		t.Fatalf("expected updateAvailable=true from persisted settings URL while ignoring ?url=, got code=%d body=%+v", updAvail.StatusCode, updBody)
	}

	sysResp := adminDo(http.MethodGet, "/api/admin/system", "")
	var sysBody map[string]any
	_ = json.NewDecoder(sysResp.Body).Decode(&sysBody)
	sysResp.Body.Close()
	if sysResp.StatusCode != http.StatusOK || sysBody["ok"] != true {
		t.Fatalf("expected 200 for /api/admin/system, got code=%d body=%+v", sysResp.StatusCode, sysBody)
	}
}

func TestMultiViewerAndHighBitrateABRAllowed(t *testing.T) {
	srv, _, _ := newTestServer(t)
	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + "/ws"

	pairOn := func(id string) string {
		pin, _ := srv.cfg.Pairing.CurrentPIN()
		return srv.cfg.Pairing.Pair(protocol.PairRequest{ClientID: id, ClientName: id, PIN: pin}).SessionToken
	}

	pub, err := ws.DialWithHeaders(ctx, wsURL, http.Header{"X-Cast-Token": []string{pairOn("def-pub")}})
	if err != nil {
		t.Fatalf("dial pub: %v", err)
	}
	defer pub.Close()
	_, _, _ = pub.ReadMessage()
	_ = pub.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgStreamStart,
		Payload: mustMarshal(protocol.StreamStartPayload{Role: protocol.RolePublisher, Codec: "H264", BitrateKbps: 12000}),
	})
	_ = readUntilEnvelopeType(t, pub, protocol.MsgStatusUpdate, 2*time.Second)
	if got := srv.cfg.ABR.CurrentBitrateKbps(); got != 12000 {
		t.Fatalf("default release should allow 12000 kbps ABR, got %d", got)
	}

	v1, err := ws.DialWithHeaders(ctx, wsURL, http.Header{"X-Cast-Token": []string{pairOn("def-v1")}})
	if err != nil {
		t.Fatalf("dial v1: %v", err)
	}
	defer v1.Close()
	_, _, _ = v1.ReadMessage()
	_ = v1.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgStreamStart,
		Payload: mustMarshal(protocol.StreamStartPayload{Role: protocol.RoleViewer, Codec: "H264"}),
	})
	_ = readUntilEnvelopeType(t, v1, protocol.MsgStatusUpdate, 2*time.Second)

	v2, err := ws.DialWithHeaders(ctx, wsURL, http.Header{"X-Cast-Token": []string{pairOn("def-v2")}})
	if err != nil {
		t.Fatalf("dial v2: %v", err)
	}
	defer v2.Close()
	_, _, _ = v2.ReadMessage()
	_ = v2.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgStreamStart,
		Payload: mustMarshal(protocol.StreamStartPayload{Role: protocol.RoleViewer, Codec: "H264"}),
	})
	_ = readUntilEnvelopeType(t, v2, protocol.MsgStatusUpdate, 2*time.Second)
	if _, _, viewers, _ := srv.hubCounts(); viewers != 2 {
		t.Fatalf("default release must allow 2 concurrent viewers without license, got %d", viewers)
	}
}

func TestRealDeviceE2EAuthRenewalFileProgressRevealPingPongAndDiagLogs(t *testing.T) {
	cfgDir := t.TempDir()
	dlDir1 := t.TempDir()
	dlDir2 := t.TempDir()

	st, err := settings.NewStore(cfgDir, "Host PC")
	if err != nil {
		t.Fatalf("new settings store: %v", err)
	}
	pm1 := pairing.NewManager(10*time.Minute, 2*time.Hour)
	if err := pm1.EnableTrustedPersistence(cfgDir); err != nil {
		t.Fatalf("enable trusted persistence: %v", err)
	}
	fileStore1, err := files.NewStore(dlDir1, 4*1024*1024)
	if err != nil {
		t.Fatalf("new file store: %v", err)
	}

	var notifyMu sync.Mutex
	var notifications []string
	var revealedMu sync.Mutex
	var revealedPaths []string

	srv1 := New(Config{
		DeviceID:      "pc-e2e-host",
		DeviceName:    "Host PC",
		HTTPPort:      18765,
		LanIPFunc:     func() string { return "127.0.0.1" },
		WSAuthTimeout: 2 * time.Second,
		Pairing:       pm1,
		Input:         input.NewController(&spyInputBackend{}),
		Handoff:       handoff.NewManager(nil, handoff.NewMemoryClipboard()),
		Files:         fileStore1,
		Settings:      st,
		DiagLogger:    diag.NewLogger(500),
		NotifyFunc: func(title, message string) {
			notifyMu.Lock()
			notifications = append(notifications, title+"|"+message)
			notifyMu.Unlock()
		},
		RevealFileFunc: func(absPath string) error {
			revealedMu.Lock()
			revealedPaths = append(revealedPaths, absPath)
			revealedMu.Unlock()
			return nil
		},
	})

	// 1. Initial pairing issues 256-bit deviceSecret + host identity
	pin1, _ := pm1.CurrentPIN()
	pairReqBody, _ := json.Marshal(protocol.PairRequest{
		ClientID:    "android-pixel",
		ClientName:  "Pixel 9",
		ClientType:  protocol.DeviceTypePhone,
		PIN:         pin1,
		WantControl: true,
	})
	reqPair := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18765/api/pair/request", bytes.NewReader(pairReqBody))
	reqPair.RemoteAddr = "192.168.1.40:50001"
	recPair := httptest.NewRecorder()
	srv1.Handler().ServeHTTP(recPair, reqPair)
	if recPair.Code != http.StatusOK {
		t.Fatalf("expected 200 on pair, got %d: %s", recPair.Code, recPair.Body.String())
	}
	var pairRes protocol.PairResponse
	_ = json.Unmarshal(recPair.Body.Bytes(), &pairRes)
	if !pairRes.OK || !strings.HasPrefix(pairRes.DeviceSecret, pairing.DeviceSecretPrefix) || pairRes.DeviceID != "pc-e2e-host" {
		t.Fatalf("unexpected PairResponse: %+v", pairRes)
	}

	// 2. Restart server with a brand new pairing.Manager loaded from same trusted_devices.json
	pm2 := pairing.NewManager(10*time.Minute, 2*time.Hour)
	if err := pm2.EnableTrustedPersistence(cfgDir); err != nil {
		t.Fatalf("reload trusted persistence: %v", err)
	}
	diagLog := diag.NewLogger(500)
	ctrl2 := input.NewController(&spyInputBackend{})
	ctrl2.SetEnabled(true)
	srv2 := New(Config{
		DeviceID:      "pc-e2e-host",
		DeviceName:    "Host PC",
		HTTPPort:      18765,
		LanIPFunc:     func() string { return "127.0.0.1" },
		WSAuthTimeout: 2 * time.Second,
		Pairing:       pm2,
		Input:         ctrl2,
		Handoff:       handoff.NewManager(nil, handoff.NewMemoryClipboard()),
		Files:         fileStore1,
		Settings:      st,
		DiagLogger:    diagLog,
		NotifyFunc: func(title, message string) {
			notifyMu.Lock()
			notifications = append(notifications, title+"|"+message)
			notifyMu.Unlock()
		},
		RevealFileFunc: func(absPath string) error {
			revealedMu.Lock()
			revealedPaths = append(revealedPaths, absPath)
			revealedMu.Unlock()
			return nil
		},
	})
	ts := httptest.NewServer(srv2.Handler())
	defer ts.Close()

	// 3. Silent renewal POST /api/pair/auth-device after restart + changed IP!
	authReqBody, _ := json.Marshal(protocol.DeviceAuthRequest{
		DeviceID:     "android-pixel",
		DeviceSecret: pairRes.DeviceSecret,
		ClientName:   "Pixel 9",
		ClientType:   protocol.DeviceTypePhone,
		WantControl:  true,
	})
	authReq := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18765/api/pair/auth-device", bytes.NewReader(authReqBody))
	authReq.RemoteAddr = "10.0.0.77:51000" // Changed IP!
	authRec := httptest.NewRecorder()
	srv2.Handler().ServeHTTP(authRec, authReq)
	if authRec.Code != http.StatusOK {
		t.Fatalf("expected 200 on auth-device after restart + IP change, got %d: %s", authRec.Code, authRec.Body.String())
	}
	var renewRes protocol.PairResponse
	_ = json.Unmarshal(authRec.Body.Bytes(), &renewRes)
	if !renewRes.OK || renewRes.SessionToken == "" {
		t.Fatalf("unexpected auth-device response: %+v", renewRes)
	}

	// 4. Connect local viewer & publisher over WS: test PING/PONG, publisher metadata + STATUS_UPDATE relay, and CONTROL_INPUT logging
	localSess := pm2.IssueLocalSession("local-viewer", "Local Console", "127.0.0.1")
	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + "/ws"
	ctx, cancel := context.WithTimeout(context.Background(), 6*time.Second)
	defer cancel()

	viewer, err := ws.DialWithHeaders(ctx, wsURL, http.Header{"X-Cast-Token": []string{localSess.Token}})
	if err != nil {
		t.Fatalf("dial viewer: %v", err)
	}
	defer viewer.Close()
	_, _, _ = viewer.ReadMessage() // initial STATUS_UPDATE

	_ = viewer.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgStreamStart,
		Payload: mustMarshal(protocol.StreamStartPayload{Role: protocol.RoleViewer, Codec: "H264"}),
	})
	_ = readUntilEnvelopeType(t, viewer, protocol.MsgStatusUpdate, 2*time.Second)

	// PING -> PONG echo
	_ = viewer.WriteJSON(protocol.WsEnvelope{
		Type:      protocol.MsgPing,
		RequestID: "ping-1",
		Payload:   mustMarshal(map[string]any{"ts": 123456}),
	})
	pongEnv := readUntilEnvelopeType(t, viewer, protocol.MsgPong, 2*time.Second)
	if pongEnv.RequestID != "ping-1" || !strings.Contains(string(pongEnv.Payload), "123456") {
		t.Fatalf("unexpected PONG envelope: %+v payload=%s", pongEnv, string(pongEnv.Payload))
	}

	// Publisher starts with rich metadata -> viewer gets STATUS_UPDATE and tray NotifyFunc fires!
	pub, err := ws.DialWithHeaders(ctx, wsURL, http.Header{"X-Cast-Token": []string{renewRes.SessionToken}})
	if err != nil {
		t.Fatalf("dial pub: %v", err)
	}
	defer pub.Close()
	_, _, _ = pub.ReadMessage()

	ctrlFalse := false
	accFalse := false
	_ = pub.WriteJSON(protocol.WsEnvelope{
		Type: protocol.MsgStreamStart,
		Payload: mustMarshal(protocol.StreamStartPayload{
			Role:                protocol.RolePublisher,
			Codec:               "H264",
			Width:               1080,
			Height:              2400,
			FPS:                 60,
			BitrateKbps:         8000,
			SourceDeviceName:    "Pixel 9",
			EncoderName:         "c2.qti.avc.encoder",
			ControlEnabled:      &ctrlFalse,
			AccessibilityActive: &accFalse,
		}),
	})
	pubStatusOnViewer := readUntilEnvelopeType(t, viewer, protocol.MsgStatusUpdate, 2*time.Second)
	if !strings.Contains(string(pubStatusOnViewer.Payload), `"sourceDeviceName":"Pixel 9"`) ||
		!strings.Contains(string(pubStatusOnViewer.Payload), `"accessibilityActive":false`) {
		t.Fatalf("viewer STATUS_UPDATE missing publisher metadata: %s", string(pubStatusOnViewer.Payload))
	}

	// Publisher sends STATUS_UPDATE enabling control & accessibility -> rebroadcast to viewer!
	ctrlTrue := true
	accTrue := true
	_ = pub.WriteJSON(protocol.WsEnvelope{
		Type: protocol.MsgStatusUpdate,
		Payload: mustMarshal(map[string]any{
			"controlEnabled":      &ctrlTrue,
			"accessibilityActive": &accTrue,
			"bitrateKbps":         10000,
		}),
	})
	updatedStatus := readUntilEnvelopeType(t, viewer, protocol.MsgStatusUpdate, 2*time.Second)
	if !strings.Contains(string(updatedStatus.Payload), `"accessibilityActive":true`) ||
		!strings.Contains(string(updatedStatus.Payload), `"bitrateKbps":10000`) {
		t.Fatalf("expected rebroadcast STATUS_UPDATE with updated control/bitrate, got %s", string(updatedStatus.Payload))
	}

	// Send a CONTROL_INPUT to verify diagnostic logging
	_ = viewer.WriteJSON(protocol.WsEnvelope{
		Type:    protocol.MsgControlInput,
		Payload: mustMarshal(protocol.ControlInputPayload{Action: protocol.ActionTap, NX: 0.5, NY: 0.5}),
	})
	time.Sleep(50 * time.Millisecond)

	// 5. File upload broadcasts FILE_TRANSFER_PROGRESS + HANDOFF_FILE_RECEIVED with SavedPath + Reveal endpoint!
	uploadReq, _ := http.NewRequest(http.MethodPost, ts.URL+"/api/files/upload", bytes.NewReader([]byte("hello-real-device-file")))
	uploadReq.Header.Set("X-Cast-Token", renewRes.SessionToken)
	uploadReq.Header.Set("X-File-Name", "report.pdf")
	uploadReq.Header.Set("X-Source-Device", "Pixel 9")
	uploadResp, err := http.DefaultClient.Do(uploadReq)
	if err != nil || uploadResp.StatusCode != http.StatusOK {
		t.Fatalf("file upload failed: err=%v resp=%v", err, uploadResp)
	}
	var upOut struct {
		OK   bool                       `json:"ok"`
		File protocol.FileTransferEntry `json:"file"`
	}
	_ = json.NewDecoder(uploadResp.Body).Decode(&upOut)
	uploadResp.Body.Close()
	if !upOut.OK || upOut.File.SavedPath == "" || !strings.HasSuffix(upOut.File.SavedPath, "report.pdf") {
		t.Fatalf("expected original filename savedPath, got %+v", upOut.File)
	}

	// Viewer must receive FILE_TRANSFER_PROGRESS and HANDOFF_FILE_RECEIVED
	progEnv := readUntilEnvelopeType(t, viewer, protocol.MsgFileTransferProgress, 2*time.Second)
	if !strings.Contains(string(progEnv.Payload), "report.pdf") {
		t.Fatalf("unexpected FILE_TRANSFER_PROGRESS payload: %s", string(progEnv.Payload))
	}
	fileRecvEnv := readUntilEnvelopeType(t, viewer, protocol.MsgHandoffFileReceived, 2*time.Second)
	if !strings.Contains(string(fileRecvEnv.Payload), `"savedPath"`) {
		t.Fatalf("expected savedPath in HANDOFF_FILE_RECEIVED: %s", string(fileRecvEnv.Payload))
	}

	// POST /api/admin/files/reveal invokes RevealFileFunc with verified path
	revReq, _ := http.NewRequest(http.MethodPost, ts.URL+"/api/admin/files/reveal", strings.NewReader(`{"fileId":"`+upOut.File.FileID+`"}`))
	revReq.Header.Set(AdminTokenHeader, srv2.AdminToken())
	revReq.Header.Set("Content-Type", "application/json")
	revResp, err := http.DefaultClient.Do(revReq)
	if err != nil || revResp.StatusCode != http.StatusOK {
		t.Fatalf("reveal file failed: err=%v resp=%v", err, revResp)
	}
	revResp.Body.Close()
	revealedMu.Lock()
	gotRevealed := append([]string(nil), revealedPaths...)
	revealedMu.Unlock()
	if len(gotRevealed) != 1 || gotRevealed[0] != upOut.File.SavedPath {
		t.Fatalf("expected RevealFileFunc called with %q, got %+v", upOut.File.SavedPath, gotRevealed)
	}

	// 6. Settings downloadsDir update applies to fileStore1
	dlPatch, _ := json.Marshal(map[string]any{"downloadsDir": dlDir2})
	setReq, _ := http.NewRequest(http.MethodPost, ts.URL+"/api/admin/settings", bytes.NewReader(dlPatch))
	setReq.Header.Set(AdminTokenHeader, srv2.AdminToken())
	setReq.Header.Set("Content-Type", "application/json")
	setResp, err := http.DefaultClient.Do(setReq)
	if err != nil || setResp.StatusCode != http.StatusOK {
		t.Fatalf("POST /api/admin/settings downloadsDir failed: err=%v resp=%v", err, setResp)
	}
	setResp.Body.Close()
	if fileStore1.Dir() != dlDir2 {
		t.Fatalf("expected fileStore dir updated to %q, got %q", dlDir2, fileStore1.Dir())
	}

	// 7. Verify notifications fired for PUBLISHER start and file received
	deadline := time.Now().Add(1 * time.Second)
	for time.Now().Before(deadline) {
		notifyMu.Lock()
		n := len(notifications)
		notifyMu.Unlock()
		if n >= 2 {
			break
		}
		time.Sleep(15 * time.Millisecond)
	}
	notifyMu.Lock()
	notifs := strings.Join(notifications, "\n")
	notifyMu.Unlock()
	if !strings.Contains(notifs, "正在投屏到本机") || !strings.Contains(notifs, "收到文件") {
		t.Fatalf("expected tray notifications for stream start and file received, got:\n%s", notifs)
	}

	// 8. Untrust device -> auth-device MUST return 401 DEVICE_UNTRUSTED
	untrustReq, _ := http.NewRequest(http.MethodPost, ts.URL+"/api/admin/devices/untrust", strings.NewReader(`{"deviceId":"android-pixel"}`))
	untrustReq.Header.Set(AdminTokenHeader, srv2.AdminToken())
	untrustReq.Header.Set("Content-Type", "application/json")
	untrustResp, err := http.DefaultClient.Do(untrustReq)
	if err != nil || untrustResp.StatusCode != http.StatusOK {
		t.Fatalf("untrust failed: err=%v resp=%v", err, untrustResp)
	}
	untrustResp.Body.Close()

	authFailReq := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18765/api/pair/auth-device", bytes.NewReader(authReqBody))
	authFailReq.RemoteAddr = "10.0.0.77:51001"
	authFailRec := httptest.NewRecorder()
	srv2.Handler().ServeHTTP(authFailRec, authFailReq)
	if authFailRec.Code != http.StatusUnauthorized || !strings.Contains(authFailRec.Body.String(), "DEVICE_UNTRUSTED") {
		t.Fatalf("expected 401 DEVICE_UNTRUSTED after untrust, got %d: %s", authFailRec.Code, authFailRec.Body.String())
	}

	// 9. Verify diagnostic log captured pairing, WS, publisher, upload, and control events
	logsText := diagLog.ExportText(nil)
	for _, needle := range []string{"PAIR auth-device renewed", "WS connected", "PUBLISHER started", "FILE_UPLOAD completed", "CONTROL_INPUT"} {
		if !strings.Contains(logsText, needle) {
			t.Fatalf("diagnostic log missing expected event %q:\n%s", needle, logsText)
		}
	}
}

func TestOneTapPairBroadcastMutualInitiatePeerTokenAndUnifiedDevices(t *testing.T) {
	srv, _, _ := newTestServer(t)
	srv.cfg.Pairing.SetRequireApproval(true)
	srv.cfg.Pairing.SetApprovalTimeout(4 * time.Second)
	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()

	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()

	// 1. Connect local admin WS to verify instantaneous PAIR_PENDING broadcast
	localSess := srv.cfg.Pairing.IssueLocalSession("local-admin-ui", "Local Console", "127.0.0.1")
	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + "/ws"
	adminWS, err := ws.DialWithHeaders(ctx, wsURL, http.Header{"X-Cast-Token": []string{localSess.Token}})
	if err != nil {
		t.Fatalf("dial admin WS: %v", err)
	}
	defer adminWS.Close()
	_, _, _ = adminWS.ReadMessage() // initial STATUS_UPDATE

	// 2. Remote phone sends ONE_TAP pair request (no PIN) with ReciprocalDeviceSecret
	pairDone := make(chan struct {
		code int
		resp protocol.PairResponse
	}, 1)
	go func() {
		body, _ := json.Marshal(protocol.PairRequest{
			Mode:                   "ONE_TAP",
			ClientID:               "phone-live-1",
			ClientName:             "Xiaomi 15",
			ClientType:             protocol.DeviceTypePhone,
			ClientPort:             18765,
			WantControl:            true,
			ReciprocalDeviceSecret: "qc_sec_phone_reciprocal_abc",
		})
		res, err := http.Post(ts.URL+"/api/pair/request", "application/json", bytes.NewReader(body))
		if err != nil {
			pairDone <- struct {
				code int
				resp protocol.PairResponse
			}{}
			return
		}
		defer res.Body.Close()
		var pr protocol.PairResponse
		_ = json.NewDecoder(res.Body).Decode(&pr)
		pairDone <- struct {
			code int
			resp protocol.PairResponse
		}{code: res.StatusCode, resp: pr}
	}()

	// Local admin WS receives PAIR_PENDING instantaneously!
	pendingEnv := readUntilEnvelopeType(t, adminWS, protocol.MsgPairPending, 2*time.Second)
	var pending pairing.PendingPair
	if err := json.Unmarshal(pendingEnv.Payload, &pending); err != nil || pending.RequestID == "" || pending.Mode != "ONE_TAP" {
		t.Fatalf("expected PAIR_PENDING with ONE_TAP mode, got env=%+v payload=%s", pendingEnv, string(pendingEnv.Payload))
	}

	// Approve via /api/admin/pair/decide
	decideBody, _ := json.Marshal(map[string]any{
		"requestId":    pending.RequestID,
		"approve":      true,
		"grantControl": true,
	})
	dReq, _ := http.NewRequest(http.MethodPost, ts.URL+"/api/admin/pair/decide", bytes.NewReader(decideBody))
	dReq.Header.Set(AdminTokenHeader, srv.AdminToken())
	dReq.Header.Set("Content-Type", "application/json")
	dResp, err := http.DefaultClient.Do(dReq)
	if err != nil || dResp.StatusCode != http.StatusOK {
		t.Fatalf("pair decide failed: err=%v resp=%v", err, dResp)
	}
	dResp.Body.Close()

	out := <-pairDone
	if out.code != http.StatusOK || !out.resp.OK || out.resp.DeviceType != protocol.DeviceTypePC {
		t.Fatalf("expected 200 OK with DeviceType=PC from one-tap pair, got %+v", out)
	}

	// Connect that phone over WS so GET /api/admin/devices marks it online=true, connected=true!
	phoneWS, err := ws.DialWithHeaders(ctx, wsURL, http.Header{"X-Cast-Token": []string{out.resp.SessionToken}})
	if err != nil {
		t.Fatalf("dial phone WS: %v", err)
	}
	defer phoneWS.Close()
	_, _, _ = phoneWS.ReadMessage()

	// 3. Mock remote peer server to test POST /api/admin/pair/initiate & POST /api/admin/peer/token end-to-end
	var mockMu sync.Mutex
	var receivedReciprocal string
	rejectAuth := false
	mockPeer := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api/pair/request":
			var pr protocol.PairRequest
			_ = json.NewDecoder(r.Body).Decode(&pr)
			if pr.Mode != "ONE_TAP" || pr.ReciprocalDeviceSecret == "" || pr.ClientType != protocol.DeviceTypePC {
				w.WriteHeader(http.StatusBadRequest)
				return
			}
			mockMu.Lock()
			receivedReciprocal = pr.ReciprocalDeviceSecret
			mockMu.Unlock()
			writeJSON(w, http.StatusOK, protocol.PairResponse{
				OK:           true,
				SessionToken: "qc_tok_peer_initial_1",
				DeviceSecret: "qc_sec_peer_longterm_xyz",
				DeviceID:     "quest-peer-99",
				DeviceName:   "客厅 Quest 3",
				DeviceType:   protocol.DeviceTypeQuest,
				Permissions:  []string{protocol.CapCastReceive, protocol.CapCastSend, protocol.CapRemoteControl},
			})
		case "/api/pair/auth-device":
			var ar protocol.DeviceAuthRequest
			_ = json.NewDecoder(r.Body).Decode(&ar)
			mockMu.Lock()
			rej := rejectAuth
			mockMu.Unlock()
			if rej || ar.DeviceSecret != "qc_sec_peer_longterm_xyz" {
				writeJSON(w, http.StatusUnauthorized, protocol.PairResponse{
					OK:    false,
					Code:  "DEVICE_UNTRUSTED",
					Error: "untrusted",
				})
				return
			}
			writeJSON(w, http.StatusOK, protocol.PairResponse{
				OK:           true,
				SessionToken: "qc_tok_peer_renewed_2",
				DeviceID:     "quest-peer-99",
				DeviceName:   "客厅 Quest 3",
				DeviceType:   protocol.DeviceTypeQuest,
				Permissions:  []string{protocol.CapCastReceive, protocol.CapRemoteControl},
			})
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer mockPeer.Close()

	peerURL, _ := url.Parse(mockPeer.URL)
	peerHost, peerPortStr := extractHostAndPort(peerURL.Host)

	adminPost := func(path string, payload any) (*http.Response, map[string]any) {
		b, _ := json.Marshal(payload)
		req, _ := http.NewRequest(http.MethodPost, ts.URL+path, bytes.NewReader(b))
		req.Header.Set(AdminTokenHeader, srv.AdminToken())
		req.Header.Set("Content-Type", "application/json")
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatalf("adminPost %s error: %v", path, err)
		}
		defer resp.Body.Close()
		var out map[string]any
		_ = json.NewDecoder(resp.Body).Decode(&out)
		return resp, out
	}

	// SSRF protection: public IP must be rejected with 400
	ssrfResp, _ := adminPost("/api/admin/pair/initiate", map[string]any{
		"ip":   "8.8.8.8",
		"port": 18765,
		"mode": "ONE_TAP",
	})
	if ssrfResp.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 SSRF block for public IP 8.8.8.8, got %d", ssrfResp.StatusCode)
	}

	// Initiate one-tap pairing to mock LAN peer
	initResp, initBody := adminPost("/api/admin/pair/initiate", map[string]any{
		"ip":          peerHost + ":" + peerPortStr,
		"mode":        "ONE_TAP",
		"wantControl": true,
	})
	if initResp.StatusCode != http.StatusOK || initBody["ok"] != true || initBody["deviceId"] != "quest-peer-99" || initBody["sessionToken"] != "qc_tok_peer_initial_1" {
		t.Fatalf("expected initiate success, status=%d body=%+v", initResp.StatusCode, initBody)
	}

	// Mutual trust verification: mock peer can authenticate inbound to PC using receivedReciprocal!
	mockMu.Lock()
	gotRecip := receivedReciprocal
	mockMu.Unlock()
	if !strings.HasPrefix(gotRecip, pairing.DeviceSecretPrefix) {
		t.Fatalf("expected mock peer to receive qc_sec_ reciprocalDeviceSecret, got %q", gotRecip)
	}
	recipBody, _ := json.Marshal(protocol.DeviceAuthRequest{
		DeviceID:     "quest-peer-99",
		DeviceSecret: gotRecip,
		ClientName:   "客厅 Quest 3",
		ClientType:   protocol.DeviceTypeQuest,
	})
	recipRes, err := http.Post(ts.URL+"/api/pair/auth-device", "application/json", bytes.NewReader(recipBody))
	if err != nil || recipRes.StatusCode != http.StatusOK {
		t.Fatalf("expected mutual inbound auth-device to succeed, err=%v resp=%v", err, recipRes)
	}
	recipRes.Body.Close()

	// 4. GET /api/admin/devices returns unified trustedCount=2, onlineCount=1 (phoneWS online, quest-peer-99 offline)
	devReq, _ := http.NewRequest(http.MethodGet, ts.URL+"/api/admin/devices", nil)
	devReq.Header.Set(AdminTokenHeader, srv.AdminToken())
	devResp, err := http.DefaultClient.Do(devReq)
	if err != nil || devResp.StatusCode != http.StatusOK {
		t.Fatalf("GET /api/admin/devices failed: err=%v resp=%v", err, devResp)
	}
	var devBody struct {
		OK           bool             `json:"ok"`
		TrustedCount int              `json:"trustedCount"`
		OnlineCount  int              `json:"onlineCount"`
		Devices      []map[string]any `json:"devices"`
	}
	_ = json.NewDecoder(devResp.Body).Decode(&devBody)
	devResp.Body.Close()
	if !devBody.OK || devBody.TrustedCount != 2 || devBody.OnlineCount != 1 {
		t.Fatalf("expected trustedCount=2 onlineCount=1, got %+v", devBody)
	}
	var phoneOnline, phoneConnected bool
	for _, d := range devBody.Devices {
		if d["deviceId"] == "phone-live-1" {
			phoneOnline, _ = d["online"].(bool)
			phoneConnected, _ = d["connected"].(bool)
		}
		if _, leaked := d["outboundSecret"]; leaked {
			t.Fatalf("GET /api/admin/devices must never expose outboundSecret!")
		}
	}
	if !phoneOnline || !phoneConnected {
		t.Fatalf("expected phone-live-1 online=true connected=true, got online=%v connected=%v", phoneOnline, phoneConnected)
	}

	// 5. POST /api/admin/peer/token returns cached token when forceRefresh=false
	tokResp1, tokBody1 := adminPost("/api/admin/peer/token", map[string]any{
		"deviceId": "quest-peer-99",
	})
	if tokResp1.StatusCode != http.StatusOK || tokBody1["sessionToken"] != "qc_tok_peer_initial_1" {
		t.Fatalf("expected cached token on forceRefresh=false, got status=%d body=%+v", tokResp1.StatusCode, tokBody1)
	}

	// forceRefresh=true calls mock peer /api/pair/auth-device and updates cached token
	tokResp2, tokBody2 := adminPost("/api/admin/peer/token", map[string]any{
		"deviceId":     "quest-peer-99",
		"forceRefresh": true,
	})
	if tokResp2.StatusCode != http.StatusOK || tokBody2["sessionToken"] != "qc_tok_peer_renewed_2" {
		t.Fatalf("expected renewed token on forceRefresh=true, got status=%d body=%+v", tokResp2.StatusCode, tokBody2)
	}

	// When mock peer returns 401 -> PC untrusts locally & returns requiresPairing=true, untrusted=true
	mockMu.Lock()
	rejectAuth = true
	mockMu.Unlock()
	tokResp3, tokBody3 := adminPost("/api/admin/peer/token", map[string]any{
		"deviceId":     "quest-peer-99",
		"forceRefresh": true,
	})
	if tokResp3.StatusCode != http.StatusUnauthorized || tokBody3["requiresPairing"] != true || tokBody3["untrusted"] != true {
		t.Fatalf("expected 401 untrusted cleanup, got status=%d body=%+v", tokResp3.StatusCode, tokBody3)
	}
	if _, stillTrusted := srv.cfg.Pairing.GetTrustedDevice("quest-peer-99"); stillTrusted {
		t.Fatalf("expected quest-peer-99 to be untrusted locally after peer 401")
	}

	// Unpaired device lookup returns 404 requiresPairing=true
	tokResp4, tokBody4 := adminPost("/api/admin/peer/token", map[string]any{
		"deviceId": "nonexistent-device",
	})
	if tokResp4.StatusCode != http.StatusNotFound || tokBody4["requiresPairing"] != true {
		t.Fatalf("expected 404 requiresPairing=true for unknown device, got status=%d body=%+v", tokResp4.StatusCode, tokBody4)
	}

	// 6. One-tap HTTP 429 rate-limit check (6th request within 60s from same IP)
	srv.cfg.Pairing.SetRequireApproval(false)
	for i := 0; i < pairing.OneTapMaxRequestsPerWindow; i++ {
		r := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18765/api/pair/request", strings.NewReader(`{"mode":"ONE_TAP","clientId":"rl-peer"}`))
		r.RemoteAddr = "192.168.1.250:5555"
		rec := httptest.NewRecorder()
		srv.Handler().ServeHTTP(rec, r)
		if rec.Code != http.StatusOK {
			t.Fatalf("one-tap %d expected 200, got %d: %s", i+1, rec.Code, rec.Body.String())
		}
	}
	r6 := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:18765/api/pair/request", strings.NewReader(`{"mode":"ONE_TAP","clientId":"rl-peer"}`))
	r6.RemoteAddr = "192.168.1.250:5555"
	rec6 := httptest.NewRecorder()
	srv.Handler().ServeHTTP(rec6, r6)
	if rec6.Code != http.StatusTooManyRequests {
		t.Fatalf("6th one-tap request expected 429, got %d: %s", rec6.Code, rec6.Body.String())
	}
}
