package pairing

import (
	"context"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"questcast-desktop/internal/protocol"
)

func TestPairingLifecycleOneTimePINAndSlidingTTL(t *testing.T) {
	now := time.Date(2026, 11, 27, 10, 0, 0, 0, time.UTC)
	mgr := NewManager(5*time.Minute, 2*time.Hour)
	mgr.SetClock(func() time.Time { return now })

	pin, exp := mgr.RefreshPIN()
	if len(pin) != 6 {
		t.Fatalf("expected 6-digit PIN, got %q", pin)
	}
	for _, ch := range pin {
		if ch < '0' || ch > '9' {
			t.Fatalf("non-digit in PIN %q", pin)
		}
	}
	if !exp.Equal(now.Add(5 * time.Minute)) {
		t.Fatalf("unexpected PIN expiry: %v", exp)
	}

	// Wrong PIN fails
	wrongPin := "000000"
	if pin == wrongPin {
		wrongPin = "111111"
	}
	bad := mgr.Pair(protocol.PairRequest{ClientID: "c1", PIN: wrongPin})
	if bad.OK {
		t.Fatalf("expected wrong PIN to fail")
	}

	// Malformed PIN fails
	if res := mgr.Pair(protocol.PairRequest{ClientID: "c1", PIN: "123"}); res.OK {
		t.Fatalf("expected short PIN to fail")
	}

	// Correct PIN succeeds, default least-privilege permissions exclude REMOTE_CONTROL
	okRes := mgr.Pair(protocol.PairRequest{
		ClientID:   "phone-1",
		ClientName: "Xiaomi 14",
		ClientType: protocol.DeviceTypePhone,
		PIN:        pin,
	})
	if !okRes.OK {
		t.Fatalf("expected pairing success, got error: %s", okRes.Error)
	}
	if !strings.HasPrefix(okRes.SessionToken, TokenPrefix) {
		t.Fatalf("expected token prefix %q, got %q", TokenPrefix, okRes.SessionToken)
	}
	if mgr.HasPermission(okRes.SessionToken, protocol.CapRemoteControl) {
		t.Fatalf("expected REMOTE_CONTROL to NOT be granted by default")
	}
	if !mgr.HasPermission(okRes.SessionToken, protocol.CapCastReceive) ||
		!mgr.HasPermission(okRes.SessionToken, protocol.CapCastSend) ||
		!mgr.HasPermission(okRes.SessionToken, protocol.CapAppHandoff) {
		t.Fatalf("expected default CAST_RECEIVE/CAST_SEND/APP_HANDOFF permissions, got %v", okRes.Permissions)
	}

	// One-time PIN: reusing the same PIN MUST fail immediately because it rotated on success
	reused := mgr.Pair(protocol.PairRequest{ClientID: "phone-2", PIN: pin})
	if reused.OK {
		t.Fatalf("expected one-time PIN reuse to be rejected")
	}
	rotatedPin, _ := mgr.CurrentPIN()
	if rotatedPin == pin {
		t.Fatalf("expected PIN to rotate after successful pairing")
	}

	// Verify valid token has NO artificial 2h/8h timeout while device remains trusted
	now = now.Add(90 * time.Minute)
	sess, valid := mgr.VerifyToken(okRes.SessionToken)
	if !valid || sess.ClientID != "phone-1" {
		t.Fatalf("expected token to verify, got valid=%v sess=%+v", valid, sess)
	}
	now = now.Add(30 * 24 * time.Hour)
	if _, valid := mgr.VerifyToken(okRes.SessionToken); !valid {
		t.Fatalf("expected trusted device session to remain valid without 2h/8h expiry")
	}

	// Revoke single token and RevokePermissionAll (must NOT delete TrustedDevice!)
	freshPin, _ := mgr.CurrentPIN()
	res2 := mgr.Pair(protocol.PairRequest{
		ClientID:    "quest-1",
		ClientName:  "Quest 3",
		PIN:         freshPin,
		WantControl: true,
	})
	if !res2.OK {
		t.Fatalf("expected second pair to succeed: %s", res2.Error)
	}
	if !mgr.HasPermission(res2.SessionToken, protocol.CapRemoteControl) {
		t.Fatalf("expected REMOTE_CONTROL when WantControl=true in auto-approve mode")
	}
	if n := mgr.RevokePermissionAll(protocol.CapRemoteControl); n != 1 {
		t.Fatalf("expected 1 session updated by RevokePermissionAll, got %d", n)
	}
	if mgr.HasPermission(res2.SessionToken, protocol.CapRemoteControl) {
		t.Fatalf("expected REMOTE_CONTROL to be revoked")
	}
	// Emergency control revoke MUST NOT untrust or remove TrustedDevice!
	foundQuest := false
	for _, td := range mgr.ListTrustedDevices() {
		if td.DeviceID == "quest-1" {
			foundQuest = true
		}
	}
	if !foundQuest {
		t.Fatalf("RevokePermissionAll must NOT remove TrustedDevice quest-1")
	}
	if !mgr.RevokeToken(res2.SessionToken) {
		t.Fatalf("expected RevokeToken to return true")
	}
	if _, valid := mgr.VerifyToken(res2.SessionToken); valid {
		t.Fatalf("expected revoked token to fail verification")
	}
}

func TestLongTermDeviceSecretAndSilentRenewalAcrossRestartAndIPChange(t *testing.T) {
	dir := t.TempDir()
	mgr1 := NewManager(10*time.Minute, 2*time.Hour)
	mgr1.SetHostIdentity("pc-host-99", "Office Desktop")
	if err := mgr1.EnableTrustedPersistence(dir); err != nil {
		t.Fatalf("EnableTrustedPersistence failed: %v", err)
	}

	pin, _ := mgr1.CurrentPIN()
	pairRes := mgr1.PairWithContext(context.Background(), protocol.PairRequest{
		ClientID:    "phone-xiaomi",
		ClientName:  "Xiaomi 14",
		ClientType:  protocol.DeviceTypePhone,
		PIN:         pin,
		WantControl: true,
	}, "192.168.1.50")
	if !pairRes.OK {
		t.Fatalf("initial pair failed: %+v", pairRes)
	}
	if !strings.HasPrefix(pairRes.DeviceSecret, DeviceSecretPrefix) || len(pairRes.DeviceSecret) < len(DeviceSecretPrefix)+64 {
		t.Fatalf("expected 256-bit qc_sec_ deviceSecret, got %q", pairRes.DeviceSecret)
	}
	if pairRes.DeviceID != "pc-host-99" || pairRes.DeviceName != "Office Desktop" {
		t.Fatalf("expected host identity in PairResponse, got id=%q name=%q", pairRes.DeviceID, pairRes.DeviceName)
	}
	if pairRes.ExpiresAtMs != 0 {
		t.Fatalf("expected ExpiresAtMs=0 (no fixed timeout), got %d", pairRes.ExpiresAtMs)
	}

	// Simulate full server restart: brand new Manager loading from same trusted_devices.json
	mgr2 := NewManager(10*time.Minute, 2*time.Hour)
	mgr2.SetHostIdentity("pc-host-99", "Office Desktop")
	if err := mgr2.EnableTrustedPersistence(dir); err != nil {
		t.Fatalf("reload EnableTrustedPersistence failed: %v", err)
	}

	// Silent renewal from a DIFFERENT IP address succeeds without PIN!
	renewRes := mgr2.AuthWithDeviceSecret(protocol.DeviceAuthRequest{
		DeviceID:     "phone-xiaomi",
		DeviceSecret: pairRes.DeviceSecret,
		ClientName:   "Xiaomi 14 Pro",
		ClientType:   protocol.DeviceTypePhone,
		WantControl:  true,
	}, "192.168.50.123")
	if !renewRes.OK || !strings.HasPrefix(renewRes.SessionToken, TokenPrefix) {
		t.Fatalf("expected AuthWithDeviceSecret to succeed after restart + IP change, got %+v", renewRes)
	}
	if !mgr2.HasPermission(renewRes.SessionToken, protocol.CapRemoteControl) {
		t.Fatalf("expected renewed session to preserve REMOTE_CONTROL permission")
	}
	trusted := mgr2.ListTrustedDevices()
	if len(trusted) != 1 || trusted[0].LastIP != "192.168.50.123" {
		t.Fatalf("expected LastIP updated to 192.168.50.123, got %+v", trusted)
	}

	// Wrong deviceSecret is rejected with DEVICE_UNTRUSTED
	badRes := mgr2.AuthWithDeviceSecret(protocol.DeviceAuthRequest{
		DeviceID:     "phone-xiaomi",
		DeviceSecret: "qc_sec_wrongsecret",
	}, "192.168.50.123")
	if badRes.OK || badRes.Code != "DEVICE_UNTRUSTED" {
		t.Fatalf("expected DEVICE_UNTRUSTED for bad secret, got %+v", badRes)
	}

	// After UntrustDevice, silent renewal MUST fail with DEVICE_UNTRUSTED
	mgr2.UntrustDevice("phone-xiaomi")
	afterUntrust := mgr2.AuthWithDeviceSecret(protocol.DeviceAuthRequest{
		DeviceID:     "phone-xiaomi",
		DeviceSecret: pairRes.DeviceSecret,
	}, "192.168.50.123")
	if afterUntrust.OK || afterUntrust.Code != "DEVICE_UNTRUSTED" {
		t.Fatalf("expected DEVICE_UNTRUSTED after UntrustDevice, got %+v", afterUntrust)
	}
}

func TestPINBruteforceLockoutAndExponentialBackoff(t *testing.T) {
	now := time.Date(2026, 11, 27, 12, 0, 0, 0, time.UTC)
	mgr := NewManager(10*time.Minute, 2*time.Hour)
	mgr.SetClock(func() time.Time { return now })

	origPin, _ := mgr.CurrentPIN()
	wrong := "999999"
	if origPin == wrong {
		wrong = "888888"
	}

	// 4 failures: not rate-limited yet, PIN unchanged
	for i := 0; i < 4; i++ {
		res := mgr.PairWithContext(context.Background(), protocol.PairRequest{ClientID: "att", PIN: wrong}, "192.168.1.99")
		if res.OK || res.RateLimited {
			t.Fatalf("attempt %d: expected non-ratelimited failure, got %+v", i+1, res)
		}
	}

	// 5th failure: triggers PIN rotation + 2s backoff
	res5 := mgr.PairWithContext(context.Background(), protocol.PairRequest{ClientID: "att", PIN: wrong}, "192.168.1.99")
	if res5.OK || !res5.RateLimited || res5.RetryAfterMs != 2000 {
		t.Fatalf("5th failure: expected RateLimited=true RetryAfterMs=2000, got %+v", res5)
	}
	newPin, _ := mgr.CurrentPIN()
	if newPin == origPin {
		t.Fatalf("expected PIN to rotate after 5 consecutive failures")
	}

	// During lockout window, even the NEW correct PIN is rate-limited
	duringLock := mgr.PairWithContext(context.Background(), protocol.PairRequest{ClientID: "att", PIN: newPin}, "192.168.1.99")
	if duringLock.OK || !duringLock.RateLimited {
		t.Fatalf("expected request during lockout to be rate-limited, got %+v", duringLock)
	}

	// Advance past first 2s lockout, fail 5 more times -> exponential backoff 4s
	now = now.Add(3 * time.Second)
	wrong2 := "777777"
	if newPin == wrong2 {
		wrong2 = "666666"
	}
	for i := 0; i < 4; i++ {
		res := mgr.PairWithContext(context.Background(), protocol.PairRequest{ClientID: "att", PIN: wrong2}, "192.168.1.99")
		if res.RateLimited {
			t.Fatalf("second wave attempt %d unexpectedly rate-limited: %+v", i+1, res)
		}
	}
	res10 := mgr.PairWithContext(context.Background(), protocol.PairRequest{ClientID: "att", PIN: wrong2}, "192.168.1.99")
	if !res10.RateLimited || res10.RetryAfterMs != 4000 {
		t.Fatalf("10th failure: expected exponential backoff 4000ms, got %+v", res10)
	}
}

func TestLocalApprovalFlowApproveAndDeny(t *testing.T) {
	mgr := NewManager(10*time.Minute, 2*time.Hour)
	mgr.SetRequireApproval(true)
	mgr.SetApprovalTimeout(3 * time.Second)

	// 1. Approve WITHOUT control
	pin1, _ := mgr.CurrentPIN()
	resCh := make(chan protocol.PairResponse, 1)
	go func() {
		resCh <- mgr.PairWithContext(context.Background(), protocol.PairRequest{
			ClientID:    "quest-a",
			ClientName:  "Quest 3 A",
			ClientType:  protocol.DeviceTypeQuest,
			PIN:         pin1,
			WantControl: true,
		}, "192.168.1.42")
	}()

	var pending []PendingPair
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		pending = mgr.ListPending()
		if len(pending) == 1 {
			break
		}
		time.Sleep(15 * time.Millisecond)
	}
	if len(pending) != 1 || pending[0].ClientIP != "192.168.1.42" || pending[0].Fingerprint == "" {
		t.Fatalf("expected 1 pending pair with IP & fingerprint, got %+v", pending)
	}
	if !mgr.Approve(pending[0].RequestID, false) {
		t.Fatalf("expected Approve to succeed")
	}
	res1 := <-resCh
	if !res1.OK || res1.SessionToken == "" {
		t.Fatalf("expected approved pair to succeed, got %+v", res1)
	}
	if mgr.HasPermission(res1.SessionToken, protocol.CapRemoteControl) {
		t.Fatalf("expected REMOTE_CONTROL to be absent when approved with grantControl=false")
	}

	// 2. Approve WITH control
	pin2, _ := mgr.CurrentPIN()
	go func() {
		resCh <- mgr.PairWithContext(context.Background(), protocol.PairRequest{
			ClientID:    "quest-b",
			ClientName:  "Quest 3 B",
			PIN:         pin2,
			WantControl: true,
		}, "192.168.1.43")
	}()
	deadline = time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		pending = mgr.ListPending()
		if len(pending) == 1 {
			break
		}
		time.Sleep(15 * time.Millisecond)
	}
	if len(pending) != 1 || !mgr.Approve(pending[0].RequestID, true) {
		t.Fatalf("expected second pending pair approval")
	}
	res2 := <-resCh
	if !res2.OK || !mgr.HasPermission(res2.SessionToken, protocol.CapRemoteControl) {
		t.Fatalf("expected REMOTE_CONTROL when approved with grantControl=true, got %+v", res2)
	}

	// 3. Deny
	pin3, _ := mgr.CurrentPIN()
	go func() {
		resCh <- mgr.PairWithContext(context.Background(), protocol.PairRequest{
			ClientID: "evil-c",
			PIN:      pin3,
		}, "192.168.1.44")
	}()
	deadline = time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		pending = mgr.ListPending()
		if len(pending) == 1 {
			break
		}
		time.Sleep(15 * time.Millisecond)
	}
	if len(pending) != 1 || !mgr.Deny(pending[0].RequestID) {
		t.Fatalf("expected pending pair deny to succeed")
	}
	res3 := <-resCh
	if res3.OK {
		t.Fatalf("expected denied pairing to fail, got %+v", res3)
	}
}

func TestPairingConcurrencyOneTimePIN(t *testing.T) {
	mgr := NewManager(10*time.Minute, 10*time.Minute)
	pin, _ := mgr.CurrentPIN()

	var okCount atomic.Int32
	var wg sync.WaitGroup
	for i := 0; i < 20; i++ {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			res := mgr.PairWithContext(context.Background(), protocol.PairRequest{
				ClientID: "worker",
				PIN:      pin,
			}, "192.168.1.20")
			if res.OK {
				okCount.Add(1)
				_, _ = mgr.VerifyToken(res.SessionToken)
			}
		}(i)
	}
	wg.Wait()

	// With one-time PIN, exactly 1 goroutine can succeed for a given PIN.
	if okCount.Load() != 1 {
		t.Fatalf("expected exactly 1 success for one-time PIN under concurrency, got %d", okCount.Load())
	}
	if mgr.ActiveSessionCount() != 1 {
		t.Fatalf("expected 1 active session, got %d", mgr.ActiveSessionCount())
	}
	mgr.RevokeAll()
	if mgr.ActiveSessionCount() != 0 {
		t.Fatalf("expected 0 sessions after RevokeAll, got %d", mgr.ActiveSessionCount())
	}
}

func TestTrustedDevicePersistenceRenameAndUntrust(t *testing.T) {
	dir := t.TempDir()
	mgr := NewManager(10*time.Minute, 2*time.Hour)
	if err := mgr.EnableTrustedPersistence(dir); err != nil {
		t.Fatalf("EnableTrustedPersistence failed: %v", err)
	}

	pin1, _ := mgr.CurrentPIN()
	res1 := mgr.PairWithContext(context.Background(), protocol.PairRequest{
		ClientID:    "quest-living",
		ClientName:  "Meta Quest 3",
		ClientType:  protocol.DeviceTypeQuest,
		PIN:         pin1,
		WantControl: true,
	}, "192.168.1.88")
	if !res1.OK {
		t.Fatalf("pair failed: %+v", res1)
	}

	list := mgr.ListTrustedDevices()
	if len(list) != 1 || list[0].DeviceID != "quest-living" || list[0].OriginalName != "Meta Quest 3" || list[0].LastIP != "192.168.1.88" || !list[0].AllowControl {
		t.Fatalf("unexpected trusted list: %+v", list)
	}

	renamed, ok := mgr.RenameTrustedDevice("quest-living", "客厅 Quest 3")
	if !ok || renamed.CustomName != "客厅 Quest 3" {
		t.Fatalf("RenameTrustedDevice failed: ok=%v td=%+v", ok, renamed)
	}

	// Reload in a brand new Manager to verify disk persistence
	mgr2 := NewManager(10*time.Minute, 2*time.Hour)
	if err := mgr2.EnableTrustedPersistence(dir); err != nil {
		t.Fatalf("reload EnableTrustedPersistence failed: %v", err)
	}
	reloaded := mgr2.ListTrustedDevices()
	if len(reloaded) != 1 || reloaded[0].CustomName != "客厅 Quest 3" || reloaded[0].Fingerprint == "" {
		t.Fatalf("unexpected reloaded trusted devices: %+v", reloaded)
	}

	// Untrust removes record AND revokes active sessions for that device
	revoked, ok := mgr.UntrustDevice("quest-living")
	if !ok || len(revoked) != 1 || revoked[0] != res1.SessionToken {
		t.Fatalf("expected UntrustDevice to revoke active session, ok=%v revoked=%v", ok, revoked)
	}
	if _, valid := mgr.VerifyToken(res1.SessionToken); valid {
		t.Fatalf("expected session token to be invalidated after UntrustDevice")
	}
	if len(mgr.ListTrustedDevices()) != 0 {
		t.Fatalf("expected 0 trusted devices after UntrustDevice")
	}
}

func TestOneTapPairingApprovalMutualTrustAndRateLimit(t *testing.T) {
	dir := t.TempDir()
	now := time.Date(2026, 11, 28, 10, 0, 0, 0, time.UTC)
	mgr := NewManager(10*time.Minute, 2*time.Hour)
	mgr.SetClock(func() time.Time { return now })
	mgr.SetHostIdentity("pc-main-1", "Main PC")
	mgr.SetRequireApproval(true)
	mgr.SetApprovalTimeout(3 * time.Second)
	if err := mgr.EnableTrustedPersistence(dir); err != nil {
		t.Fatalf("EnableTrustedPersistence failed: %v", err)
	}

	origPIN, _ := mgr.CurrentPIN()

	// 1. One-tap request without PIN triggers pending approval and does NOT consume PIN.
	resCh := make(chan protocol.PairResponse, 1)
	go func() {
		resCh <- mgr.PairWithContext(context.Background(), protocol.PairRequest{
			Mode:                   "ONE_TAP",
			ClientID:               "phone-onetap-1",
			ClientName:             "Pixel 9 Pro",
			ClientType:             protocol.DeviceTypePhone,
			ClientPort:             18888,
			WantControl:            true,
			ReciprocalDeviceSecret: "qc_sec_remote_outbound_secret_1234567890",
		}, "192.168.1.60")
	}()

	var pending []PendingPair
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		pending = mgr.ListPending()
		if len(pending) == 1 {
			break
		}
		time.Sleep(15 * time.Millisecond)
	}
	if len(pending) != 1 || pending[0].Mode != "ONE_TAP" || pending[0].ClientPort != 18888 {
		t.Fatalf("expected 1 ONE_TAP pending request with port 18888, got %+v", pending)
	}
	if !mgr.Approve(pending[0].RequestID, true) {
		t.Fatalf("expected Approve to succeed")
	}
	res := <-resCh
	if !res.OK || res.SessionToken == "" || res.DeviceSecret == "" || res.DeviceType != protocol.DeviceTypePC {
		t.Fatalf("unexpected one-tap pair response: %+v", res)
	}
	// PIN must NOT have rotated for one-tap pairing
	if afterPIN, _ := mgr.CurrentPIN(); afterPIN != origPIN {
		t.Fatalf("expected PIN to remain unchanged on one-tap pairing: before=%s after=%s", origPIN, afterPIN)
	}

	// Verify mutual trust persisted (both DeviceSecretHash AND OutboundSecret + HttpPort)
	td, ok := mgr.GetTrustedDevice("phone-onetap-1")
	if !ok {
		t.Fatalf("expected GetTrustedDevice to find phone-onetap-1")
	}
	if td.OutboundSecret != "qc_sec_remote_outbound_secret_1234567890" || td.HttpPort != 18888 || td.DeviceSecretHash == "" {
		t.Fatalf("expected atomic mutual trust fields persisted, got %+v", td)
	}
	if byIP, ok := mgr.FindTrustedByIP("192.168.1.60"); !ok || byIP.DeviceID != "phone-onetap-1" {
		t.Fatalf("expected FindTrustedByIP to locate phone-onetap-1, got ok=%v td=%+v", ok, byIP)
	}
	if !mgr.UpdateOutboundSession("phone-onetap-1", "192.168.1.61", 18889, "qc_tok_outbound_fresh") {
		t.Fatalf("expected UpdateOutboundSession to succeed")
	}
	td2, _ := mgr.GetTrustedDevice("phone-onetap-1")
	if td2.LastIP != "192.168.1.61" || td2.HttpPort != 18889 || td2.OutboundToken != "qc_tok_outbound_fresh" {
		t.Fatalf("unexpected updated outbound session: %+v", td2)
	}

	// 2. RegisterMutualOutbound persists BOTH inbound verification and outbound credentials
	inSecret := GenerateDeviceSecret()
	reg := mgr.RegisterMutualOutbound("quest-mutual", "Quest 3", protocol.DeviceTypeQuest, "192.168.1.77", 18765, "qc_sec_quest_out", "qc_tok_quest_out", inSecret, true)
	if reg.OutboundSecret != "qc_sec_quest_out" || reg.OutboundToken != "qc_tok_quest_out" || reg.DeviceSecretHash == "" {
		t.Fatalf("unexpected RegisterMutualOutbound result: %+v", reg)
	}
	// Remote Quest can authenticate inbound to PC using inSecret immediately!
	inAuth := mgr.AuthWithDeviceSecret(protocol.DeviceAuthRequest{
		DeviceID:     "quest-mutual",
		DeviceSecret: inSecret,
		ClientName:   "Quest 3",
		ClientType:   protocol.DeviceTypeQuest,
	}, "192.168.1.77")
	if !inAuth.OK || inAuth.DeviceType != protocol.DeviceTypePC {
		t.Fatalf("expected mutual inbound AuthWithDeviceSecret to succeed, got %+v", inAuth)
	}
	// Reloading from disk preserves OutboundSecret even after inbound auth!
	mgrReload := NewManager(10*time.Minute, 2*time.Hour)
	if err := mgrReload.EnableTrustedPersistence(dir); err != nil {
		t.Fatalf("reload failed: %v", err)
	}
	reloadedQuest, ok := mgrReload.GetTrustedDevice("quest-mutual")
	if !ok || reloadedQuest.OutboundSecret != "qc_sec_quest_out" || reloadedQuest.DeviceSecretHash == "" {
		t.Fatalf("expected inbound auth & reload to preserve mutual secrets, got ok=%v td=%+v", ok, reloadedQuest)
	}

	// UntrustDevice removes unified record (both inbound & outbound)
	if _, existed := mgr.UntrustDevice("quest-mutual"); !existed {
		t.Fatalf("expected UntrustDevice to succeed")
	}
	if _, ok := mgr.GetTrustedDevice("quest-mutual"); ok {
		t.Fatalf("expected quest-mutual to be removed after UntrustDevice")
	}

	// 3. One-tap per-IP rate limit: max 5 per 60s window -> 6th returns RateLimited=true
	mgr.SetRequireApproval(false)
	for i := 0; i < OneTapMaxRequestsPerWindow; i++ {
		r := mgr.PairWithContext(context.Background(), protocol.PairRequest{
			Mode:     "ONE_TAP",
			ClientID: "spam-client",
		}, "192.168.1.200")
		if !r.OK || r.RateLimited {
			t.Fatalf("one-tap request %d should succeed, got %+v", i+1, r)
		}
	}
	r6 := mgr.PairWithContext(context.Background(), protocol.PairRequest{
		Mode:     "ONE_TAP",
		ClientID: "spam-client",
	}, "192.168.1.200")
	if r6.OK || !r6.RateLimited || r6.RetryAfterMs <= 0 {
		t.Fatalf("6th one-tap request within 60s must be rate-limited, got %+v", r6)
	}
	// After 61 seconds, rate limit window clears
	now = now.Add(61 * time.Second)
	rAfter := mgr.PairWithContext(context.Background(), protocol.PairRequest{
		Mode:     "ONE_TAP",
		ClientID: "spam-client",
	}, "192.168.1.200")
	if !rAfter.OK {
		t.Fatalf("expected one-tap to succeed after 60s window, got %+v", rAfter)
	}
}
