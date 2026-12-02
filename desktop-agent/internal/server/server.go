package server

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"mime"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"questcast-desktop/internal/buildinfo"
	"questcast-desktop/internal/diag"
	"questcast-desktop/internal/discovery"
	"questcast-desktop/internal/files"
	"questcast-desktop/internal/handoff"
	"questcast-desktop/internal/input"
	"questcast-desktop/internal/pairing"
	"questcast-desktop/internal/protocol"
	"questcast-desktop/internal/settings"
	"questcast-desktop/internal/syswin"
	"questcast-desktop/internal/updater"
	"questcast-desktop/internal/ws"
)

const (
	AdminCookieName          = "qc_admin"
	AdminTokenHeader         = "X-Admin-Token"
	DefaultWSAuthTimeout     = 3 * time.Second
	DefaultWSReadTimeout     = 30 * time.Second
	DefaultWSPingInterval    = 10 * time.Second
	DefaultMaxWSConnections  = 32
	DefaultMaxWSPerIP        = 8
	DefaultABRWindow         = 6 * time.Second
	PreAuthMaxPayloadBytes   = 64 * 1024
	PublisherMaxPayloadBytes = ws.MaxMessageSize
	MaxControlTextBytes      = 4096
)

// Config holds dependencies for the QuestLinkCast HTTP + WebSocket server.
type Config struct {
	DeviceID          string
	DeviceName        string
	HTTPPort          int
	DiscoveryPort     int
	LanIPFunc         func() string
	AllowedHosts      []string
	WSAuthTimeout     time.Duration
	WSReadTimeout     time.Duration
	WSPingInterval    time.Duration
	MaxWSConnections  int
	MaxWSPerIP        int
	Pairing           *pairing.Manager
	Discovery         *discovery.Engine
	Input             *input.Controller
	Handoff           *handoff.Manager
	Files             *files.Store
	ABR               *protocol.AdaptiveBitrateController
	Settings          *settings.Store
	DiagLogger        *diag.Logger
	UpdateManifestURL string
	TrayActive        bool
	SingleInstance    bool
	ExecutablePath    string
	OnAutoStartChange func(enabled bool) error
	NotifyFunc        func(title, message string)
	RevealFileFunc    func(absPath string) error
	WebFS             fs.FS
	Logf              func(format string, args ...any)
}

type videoItem struct {
	data       []byte
	isConfig   bool
	isKeyframe bool
}

type controlTask struct {
	requestID string
	payload   protocol.ControlInputPayload
}

type closeDirective struct {
	code   uint16
	reason string
}

type viewerMetricWindow struct {
	hasSample   bool
	sampleAt    time.Time
	lastSample  protocol.StreamMetricsPayload
	serverDrops []serverDropEvent
}

type serverDropEvent struct {
	at    time.Time
	count int
}

type wsClient struct {
	id         string
	conn       *ws.Conn
	remoteIP   string
	isLoopback bool

	mu            sync.RWMutex
	role          string
	authenticated bool
	isLocalAdmin  bool
	sessionToken  string
	deviceID      string
	clientName    string

	// Dedicated single-writer channels with strict priority: text > ping > video/audio.
	textCh  chan []byte
	pingCh  chan []byte
	videoCh chan videoItem
	audioCh chan []byte
	closeCh chan closeDirective

	// Non-blocking per-client control worker channel.
	ctrlCh chan controlTask

	videoMu       sync.Mutex
	waitingForIDR bool
	audioMu       sync.Mutex

	done         chan struct{}
	writeDone    chan struct{}
	doneOnce     sync.Once
	gracefulOnce sync.Once
	slotReleased atomic.Bool
}

func newWSClient(id string, conn *ws.Conn, remoteIP string, isLoopback bool) *wsClient {
	return &wsClient{
		id:         id,
		conn:       conn,
		remoteIP:   remoteIP,
		isLoopback: isLoopback,
		textCh:     make(chan []byte, 32),
		pingCh:     make(chan []byte, 1),
		videoCh:    make(chan videoItem, 4),
		audioCh:    make(chan []byte, 8),
		closeCh:    make(chan closeDirective, 1),
		ctrlCh:     make(chan controlTask, 32),
		done:       make(chan struct{}),
		writeDone:  make(chan struct{}),
	}
}

func (c *wsClient) isAuthenticated() bool {
	c.mu.RLock()
	ok := c.authenticated
	c.mu.RUnlock()
	return ok
}

func (c *wsClient) authInfo() (authenticated bool, token string, isLocalAdmin bool) {
	c.mu.RLock()
	authenticated = c.authenticated
	token = c.sessionToken
	isLocalAdmin = c.isLocalAdmin
	c.mu.RUnlock()
	return
}

func (c *wsClient) deviceIDValue() string {
	c.mu.RLock()
	id := c.deviceID
	c.mu.RUnlock()
	return id
}

func (c *wsClient) forceClose() {
	c.doneOnce.Do(func() {
		close(c.done)
	})
	_ = c.conn.Close()
}

func (c *wsClient) close() {
	c.forceClose()
}

func (c *wsClient) closeWithCode(code uint16, reason string) {
	c.gracefulOnce.Do(func() {
		select {
		case <-c.done:
			return
		case c.closeCh <- closeDirective{code: code, reason: reason}:
		default:
			c.forceClose()
			return
		}
		select {
		case <-c.writeDone:
		case <-time.After(500 * time.Millisecond):
			c.doneOnce.Do(func() {
				close(c.done)
			})
			_ = c.conn.CloseWithCode(code, reason)
		}
	})
}

func (c *wsClient) enqueueText(data []byte) bool {
	select {
	case <-c.done:
		return false
	case c.textCh <- data:
		return true
	default:
		return false
	}
}

func (c *wsClient) enqueuePing(payload []byte) {
	select {
	case <-c.done:
		return
	case c.pingCh <- payload:
	default:
	}
}

func (c *wsClient) videoQueueLen() int {
	return len(c.videoCh)
}

func (c *wsClient) isWaitingForIDR() bool {
	c.videoMu.Lock()
	w := c.waitingForIDR
	c.videoMu.Unlock()
	return w
}

// enqueueVideo enqueues a video frame with bounded backpressure and Wait-for-IDR recovery.
// Config frames (FlagConfig) and Keyframes (FlagKeyframe) are NEVER silently dropped behind P-frames.
// Returns (droppedCount, shouldRequestKeyframe).
func (c *wsClient) enqueueVideo(frame []byte, isConfig, isKeyframe bool) (int, bool) {
	select {
	case <-c.done:
		return 0, false
	default:
	}

	item := videoItem{
		data:       frame,
		isConfig:   isConfig,
		isKeyframe: isKeyframe,
	}

	c.videoMu.Lock()
	defer c.videoMu.Unlock()

	select {
	case <-c.done:
		return 0, false
	default:
	}

	// 1. Codec Config frame (SPS/PPS): ALWAYS preserve; never drop behind P-frames.
	if isConfig {
		select {
		case c.videoCh <- item:
			if isKeyframe {
				c.waitingForIDR = false
			}
			return 0, false
		default:
		}
		// Queue full: drain non-config frames to guarantee space for this config frame.
		kept := make([]videoItem, 0, cap(c.videoCh))
		dropped := 0
		for {
			select {
			case old := <-c.videoCh:
				if old.isConfig {
					kept = append(kept, old)
				} else {
					dropped++
				}
			default:
				goto drainedConfig
			}
		}
	drainedConfig:
		// Ensure room for the new config frame (evict oldest config only if all slots were config).
		for len(kept) >= cap(c.videoCh) {
			kept = kept[1:]
			dropped++
		}
		for _, k := range kept {
			select {
			case c.videoCh <- k:
			default:
			}
		}
		select {
		case c.videoCh <- item:
		default:
		}
		if isKeyframe {
			c.waitingForIDR = false
		} else if dropped > 0 {
			c.waitingForIDR = true
		}
		return dropped, dropped > 0 && !isKeyframe
	}

	// 2. Keyframe (IDR): NEVER drop behind P-frames; clears waitingForIDR.
	if isKeyframe {
		select {
		case c.videoCh <- item:
			c.waitingForIDR = false
			return 0, false
		default:
		}
		// Queue full: flush non-config frames while preserving any queued config frame(s).
		kept := make([]videoItem, 0, cap(c.videoCh))
		dropped := 0
		for {
			select {
			case old := <-c.videoCh:
				if old.isConfig {
					kept = append(kept, old)
				} else {
					dropped++
				}
			default:
				goto drainedKeyframe
			}
		}
	drainedKeyframe:
		for len(kept) >= cap(c.videoCh) {
			kept = kept[1:]
			dropped++
		}
		for _, k := range kept {
			select {
			case c.videoCh <- k:
			default:
			}
		}
		select {
		case c.videoCh <- item:
		default:
		}
		c.waitingForIDR = false
		return dropped, false
	}

	// 3. Delta P-frame: drop immediately while waiting for an IDR keyframe.
	if c.waitingForIDR {
		return 1, true
	}

	select {
	case c.videoCh <- item:
		return 0, false
	default:
	}

	// Video queue full on P-frame: flush all queued non-config video frames,
	// preserve any config frames, enter waitingForIDR, and request an IDR keyframe.
	kept := make([]videoItem, 0, cap(c.videoCh))
	flushed := 0
	for {
		select {
		case old := <-c.videoCh:
			if old.isConfig {
				kept = append(kept, old)
			} else {
				flushed++
			}
		default:
			goto drainedDelta
		}
	}
drainedDelta:
	for _, k := range kept {
		select {
		case c.videoCh <- k:
		default:
		}
	}
	c.waitingForIDR = true
	return flushed + 1, true
}

// enqueueAudio enqueues an audio frame into the dedicated audio queue (cap 8, drop oldest on overflow).
func (c *wsClient) enqueueAudio(frame []byte) {
	select {
	case <-c.done:
		return
	default:
	}
	c.audioMu.Lock()
	defer c.audioMu.Unlock()
	select {
	case c.audioCh <- frame:
		return
	default:
		select {
		case <-c.audioCh:
		default:
		}
		select {
		case c.audioCh <- frame:
		default:
		}
	}
}

// writeLoop is the single dedicated goroutine owning all WebSocket writes for this client.
// Enforces strict priority: text control > ping > video / audio.
func (c *wsClient) writeLoop() {
	defer close(c.writeDone)
	const writeTimeout = 5 * time.Second

	writeText := func(msg []byte) bool {
		if err := c.conn.WriteTextWithDeadline(msg, time.Now().Add(writeTimeout)); err != nil {
			c.forceClose()
			return false
		}
		return true
	}
	writePing := func(payload []byte) bool {
		if err := c.conn.WritePingWithDeadline(payload, time.Now().Add(writeTimeout)); err != nil {
			c.forceClose()
			return false
		}
		return true
	}
	writeBin := func(data []byte) bool {
		if err := c.conn.WriteBinaryWithDeadline(data, time.Now().Add(writeTimeout)); err != nil {
			c.forceClose()
			return false
		}
		return true
	}

	handleClose := func(cd closeDirective) {
		for {
			select {
			case msg := <-c.textCh:
				if !writeText(msg) {
					return
				}
			default:
				c.doneOnce.Do(func() {
					close(c.done)
				})
				_ = c.conn.CloseWithCode(cd.code, cd.reason)
				return
			}
		}
	}

	for {
		// 0. Check shutdown or graceful close first.
		select {
		case <-c.done:
			return
		case cd := <-c.closeCh:
			handleClose(cd)
			return
		default:
		}

		// 1. Strict Priority 1: text control frames.
		select {
		case msg := <-c.textCh:
			if !writeText(msg) {
				return
			}
			continue
		default:
		}

		// 2. Strict Priority 2: heartbeat ping frames.
		select {
		case payload := <-c.pingCh:
			if !writePing(payload) {
				return
			}
			continue
		default:
		}

		// 3. Block until any channel becomes ready.
		select {
		case <-c.done:
			return
		case cd := <-c.closeCh:
			handleClose(cd)
			return
		case msg := <-c.textCh:
			if !writeText(msg) {
				return
			}
		case payload := <-c.pingCh:
			if !writePing(payload) {
				return
			}
		case vf := <-c.videoCh:
			if !writeBin(vf.data) {
				return
			}
		case af := <-c.audioCh:
			if !writeBin(af) {
				return
			}
		}
	}
}

// Server serves the embedded Web Console, REST API, and full-duplex WebSocket media/control hub.
type Server struct {
	cfg            Config
	mux            *http.ServeMux
	rootHandler    http.Handler
	httpSrv        *http.Server
	adminToken     string
	wsAuthTimeout  time.Duration
	wsReadTimeout  time.Duration
	wsPingInterval time.Duration
	maxWSConns     int
	maxWSPerIP     int
	abrWindow      time.Duration
	nowFn          func() time.Time
	clientSeq      atomic.Uint64

	hubMu      sync.RWMutex
	clients    map[*wsClient]struct{}
	wsTotal    int
	wsPerIP    map[string]int
	publisher  *wsClient
	streamInfo *protocol.StreamStartPayload

	configMu          sync.RWMutex
	latestConfigFrame []byte
	latestKeyframe    []byte

	keyframeReqMu     sync.Mutex
	lastKeyframeReqAt time.Time

	metricsMu     sync.Mutex
	viewerMetrics map[*wsClient]*viewerMetricWindow

	cfgMu           sync.RWMutex
	deviceName      string
	diagLogger      *diag.Logger
	lastUpdateCheck *updater.CheckResult
}

func generateAdminToken() string {
	b := make([]byte, 32)
	if _, err := rand.Read(b); err != nil {
		panic(fmt.Sprintf("server: crypto/rand admin token failed: %v", err))
	}
	return hex.EncodeToString(b)
}

// New creates a new QuestLinkCast HTTP + WebSocket Server.
func New(cfg Config) *Server {
	if cfg.HTTPPort <= 0 {
		cfg.HTTPPort = protocol.DefaultHTTPPort
	}
	if cfg.DiscoveryPort <= 0 {
		cfg.DiscoveryPort = protocol.DefaultDiscoveryPort
	}
	if cfg.DeviceName == "" {
		cfg.DeviceName = "QuestLinkCast Desktop"
	}
	if cfg.DeviceID == "" {
		cfg.DeviceID = "pc-questcast"
	}
	if cfg.LanIPFunc == nil {
		cfg.LanIPFunc = discovery.LocalLANIP
	}
	if cfg.WSAuthTimeout <= 0 {
		cfg.WSAuthTimeout = DefaultWSAuthTimeout
	}
	if cfg.WSReadTimeout <= 0 {
		cfg.WSReadTimeout = DefaultWSReadTimeout
	}
	if cfg.WSPingInterval <= 0 {
		cfg.WSPingInterval = DefaultWSPingInterval
	}
	if cfg.MaxWSConnections <= 0 {
		cfg.MaxWSConnections = DefaultMaxWSConnections
	}
	if cfg.MaxWSPerIP <= 0 {
		cfg.MaxWSPerIP = DefaultMaxWSPerIP
	}
	if cfg.Pairing == nil {
		cfg.Pairing = pairing.NewManager(0, 0)
	}
	if cfg.Input == nil {
		cfg.Input = input.NewController(nil)
	}
	if cfg.Handoff == nil {
		cfg.Handoff = handoff.NewManager(nil, nil)
	}
	if cfg.Files == nil {
		if st, err := files.NewStore("", files.DefaultMaxFileBytes); err == nil {
			cfg.Files = st
		} else if st, err2 := files.NewStore(filepath.Join(os.TempDir(), "questcast-downloads"), files.DefaultMaxFileBytes); err2 == nil {
			cfg.Files = st
		}
	}
	if cfg.ABR == nil {
		cfg.ABR = protocol.NewAdaptiveBitrateController(protocol.ABRDefaultBitrateKbps)
	}
	cfg.ABR.SetMaxBitrateKbps(protocol.ABRMaxBitrateKbps)
	diagLogger := cfg.DiagLogger
	if diagLogger == nil {
		diagLogger = diag.NewLogger(diag.DefaultCapacity)
	}
	if cfg.Logf == nil {
		cfg.Logf = diagLogger.Logf
	}
	if cfg.ExecutablePath == "" {
		if exe, err := os.Executable(); err == nil {
			cfg.ExecutablePath = exe
		}
	}
	if cfg.RevealFileFunc == nil {
		cfg.RevealFileFunc = defaultRevealFile
	}

	s := &Server{
		cfg:            cfg,
		mux:            http.NewServeMux(),
		adminToken:     generateAdminToken(),
		wsAuthTimeout:  cfg.WSAuthTimeout,
		wsReadTimeout:  cfg.WSReadTimeout,
		wsPingInterval: cfg.WSPingInterval,
		maxWSConns:     cfg.MaxWSConnections,
		maxWSPerIP:     cfg.MaxWSPerIP,
		abrWindow:      DefaultABRWindow,
		nowFn:          time.Now,
		clients:        make(map[*wsClient]struct{}),
		wsPerIP:        make(map[string]int),
		viewerMetrics:  make(map[*wsClient]*viewerMetricWindow),
		deviceName:     cfg.DeviceName,
		diagLogger:     diagLogger,
	}
	cfg.Pairing.SetHostIdentity(cfg.DeviceID, cfg.DeviceName)
	cfg.Pairing.SetOnPendingPair(func(p pairing.PendingPair) {
		s.logf("PAIR pending approval: mode=%s client=%q (%s) ip=%s reqId=%s", p.Mode, p.ClientName, p.ClientID, p.ClientIP, p.RequestID)
		s.broadcastPairPending(p)
		s.notify("新设备请求配对", fmt.Sprintf("%s (%s) 请求连接，点击打开控制台确认", p.ClientName, p.ClientIP))
	})
	s.registerRoutes()
	s.rootHandler = s.hostCheckMiddleware(s.mux)
	return s
}

func defaultRevealFile(absPath string) error {
	if os.Getenv("QUESTCAST_SKIP_EXPLORER") == "1" {
		return nil
	}
	if runtime.GOOS == "windows" {
		return exec.Command("explorer.exe", "/select,"+absPath).Start()
	}
	return nil
}

func (s *Server) notify(title, message string) {
	if s.cfg.NotifyFunc == nil {
		return
	}
	fn := s.cfg.NotifyFunc
	go fn(title, message)
}

func (s *Server) logf(format string, args ...any) {
	if s.diagLogger != nil {
		s.diagLogger.Logf(format, args...)
	} else if s.cfg.Logf != nil {
		s.cfg.Logf(format, args...)
	}
}

func (s *Server) getDeviceName() string {
	s.cfgMu.RLock()
	name := s.deviceName
	s.cfgMu.RUnlock()
	return name
}

func (s *Server) setDeviceName(name string) {
	trimmed := strings.TrimSpace(name)
	if trimmed == "" {
		return
	}
	s.cfgMu.Lock()
	s.deviceName = trimmed
	s.cfgMu.Unlock()
	if s.cfg.Pairing != nil {
		s.cfg.Pairing.SetHostIdentity(s.cfg.DeviceID, trimmed)
	}
}

func (s *Server) effectiveUpdateManifestURL() string {
	if s.cfg.Settings != nil {
		if u := strings.TrimSpace(s.cfg.Settings.Get().UpdateManifestURL); u != "" {
			return u
		}
	}
	if u := strings.TrimSpace(s.cfg.UpdateManifestURL); u != "" {
		return u
	}
	return strings.TrimSpace(buildinfo.DefaultUpdateURL)
}

// StartBackgroundUpdateCheck kicks off a non-blocking startup update check when a manifest URL is configured.
func (s *Server) StartBackgroundUpdateCheck(ctx context.Context) {
	manifestURL := s.effectiveUpdateManifestURL()
	if manifestURL == "" {
		return
	}
	go func() {
		checkCtx, cancel := context.WithTimeout(ctx, 10*time.Second)
		defer cancel()
		res, err := updater.Check(checkCtx, manifestURL, buildinfo.Version, buildinfo.BuildNumberInt())
		if err != nil {
			s.logf("background update check failed: %v", err)
			return
		}
		s.cfgMu.Lock()
		cp := res
		s.lastUpdateCheck = &cp
		s.cfgMu.Unlock()
		if res.UpdateAvailable && res.Latest != nil {
			s.logf("update available: v%s (build %d)", res.Latest.VersionName, res.Latest.BuildNumber)
		} else {
			s.logf("background update check completed: up to date (v%s)", buildinfo.Version)
		}
	}()
}

func (s *Server) now() time.Time {
	if s.nowFn != nil {
		return s.nowFn()
	}
	return time.Now()
}

// AdminToken returns the server's generated 256-bit local admin token (for CLI/tests).
func (s *Server) AdminToken() string {
	return s.adminToken
}

func (s *Server) registerRoutes() {
	// Public / paired-client API routes (strict Origin check, never wildcard *)
	s.mux.HandleFunc("/api/info", s.apiOriginGuard(s.handleInfo))
	s.mux.HandleFunc("/api/about", s.apiOriginGuard(s.handleAbout))
	s.mux.HandleFunc("/api/peers", s.apiOriginGuard(s.handlePeers))
	s.mux.HandleFunc("/api/pair/request", s.apiOriginGuard(s.handlePairRequest))
	s.mux.HandleFunc("/api/pair/auth-device", s.apiOriginGuard(s.handlePairAuthDevice))
	s.mux.HandleFunc("/api/apps", s.apiOriginGuard(s.handleApps))
	s.mux.HandleFunc("/api/handoff", s.apiOriginGuard(s.handleHandoff))
	s.mux.HandleFunc("/api/handoff/history", s.apiOriginGuard(s.handleHandoffHistory))
	s.mux.HandleFunc("/api/clipboard", s.apiOriginGuard(s.handleClipboard))
	s.mux.HandleFunc("/api/files/upload", s.apiOriginGuard(s.handleFileUpload))
	s.mux.HandleFunc("/api/files/download", s.apiOriginGuard(s.handleFileDownload))
	s.mux.HandleFunc("/api/files", s.apiOriginGuard(s.handleFiles))

	// Local loopback admin-only endpoints (loopback + qc_admin/X-Admin-Token + strict POST CSRF checks)
	s.mux.HandleFunc("/api/admin/pin", s.requireLocalAdmin(s.handleAdminPin))
	s.mux.HandleFunc("/api/admin/session", s.requireLocalAdmin(s.handleAdminSession))
	s.mux.HandleFunc("/api/admin/sessions", s.requireLocalAdmin(s.handleAdminSessions))
	s.mux.HandleFunc("/api/admin/sessions/revoke", s.requireLocalAdmin(s.handleAdminSessionsRevoke))
	s.mux.HandleFunc("/api/admin/pair/pending", s.requireLocalAdmin(s.handleAdminPairPending))
	s.mux.HandleFunc("/api/admin/pair/decide", s.requireLocalAdmin(s.handleAdminPairDecide))
	s.mux.HandleFunc("/api/admin/pair/initiate", s.requireLocalAdmin(s.handleAdminPairInitiate))
	s.mux.HandleFunc("/api/admin/peer/token", s.requireLocalAdmin(s.handleAdminPeerToken))
	s.mux.HandleFunc("/api/admin/devices", s.requireLocalAdmin(s.handleAdminDevices))
	s.mux.HandleFunc("/api/admin/devices/rename", s.requireLocalAdmin(s.handleAdminDevicesRename))
	s.mux.HandleFunc("/api/admin/devices/untrust", s.requireLocalAdmin(s.handleAdminDevicesUntrust))
	s.mux.HandleFunc("/api/admin/settings", s.requireLocalAdmin(s.handleAdminSettings))
	s.mux.HandleFunc("/api/admin/update/check", s.requireLocalAdmin(s.handleAdminUpdateCheck))
	s.mux.HandleFunc("/api/admin/logs/export", s.requireLocalAdmin(s.handleAdminLogsExport))
	s.mux.HandleFunc("/api/admin/system", s.requireLocalAdmin(s.handleAdminSystem))
	s.mux.HandleFunc("/api/admin/files/reveal", s.requireLocalAdmin(s.handleAdminFilesReveal))
	s.mux.HandleFunc("/api/control/toggle", s.requireLocalAdmin(s.handleControlToggle))
	s.mux.HandleFunc("/api/pin/refresh", s.requireLocalAdmin(s.handlePinRefresh))

	// WebSocket endpoint
	s.mux.HandleFunc("/ws", s.handleWS)

	// Embedded Web Console with local admin cookie issuance on loopback GET /
	var fileHandler http.Handler
	if s.cfg.WebFS != nil {
		fileHandler = http.FileServer(http.FS(s.cfg.WebFS))
	} else {
		fileHandler = http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set("Content-Type", "text/plain; charset=utf-8")
			_, _ = w.Write([]byte("QuestLinkCast Desktop Agent"))
		})
	}
	s.mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodGet && (r.URL.Path == "/" || r.URL.Path == "/index.html") && isLoopbackRemoteAddr(r.RemoteAddr) {
			http.SetCookie(w, &http.Cookie{
				Name:     AdminCookieName,
				Value:    s.adminToken,
				Path:     "/",
				HttpOnly: true,
				SameSite: http.SameSiteStrictMode,
			})
		}
		fileHandler.ServeHTTP(w, r)
	})
}

// Handler returns the root http.Handler wrapped with DNS rebinding protection.
func (s *Server) Handler() http.Handler {
	return s.rootHandler
}

// ListenAndServe starts listening on :<HTTPPort>.
func (s *Server) ListenAndServe() error {
	addr := fmt.Sprintf(":%d", s.cfg.HTTPPort)
	s.httpSrv = &http.Server{
		Addr:              addr,
		Handler:           s.rootHandler,
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       60 * time.Second,
	}
	return s.httpSrv.ListenAndServe()
}

// Shutdown gracefully stops the HTTP server and closes active WebSocket connections.
func (s *Server) Shutdown(ctx context.Context) error {
	s.hubMu.Lock()
	for c := range s.clients {
		c.close()
	}
	s.clients = make(map[*wsClient]struct{})
	s.wsTotal = 0
	s.wsPerIP = make(map[string]int)
	s.publisher = nil
	s.streamInfo = nil
	s.hubMu.Unlock()

	s.setLatestConfigFrame(nil)
	s.clearViewerMetrics()
	if s.cfg.Input != nil {
		_ = s.cfg.Input.ReleaseAllPressed()
	}

	if s.httpSrv != nil {
		return s.httpSrv.Shutdown(ctx)
	}
	return nil
}

func (s *Server) setLatestConfigFrame(frame []byte) {
	s.configMu.Lock()
	s.latestConfigFrame = frame
	if frame == nil {
		s.latestKeyframe = nil
	}
	s.configMu.Unlock()
}

func (s *Server) getLatestConfigFrame() []byte {
	s.configMu.RLock()
	f := s.latestConfigFrame
	s.configMu.RUnlock()
	return f
}

func (s *Server) setLatestKeyframe(frame []byte) {
	s.configMu.Lock()
	s.latestKeyframe = frame
	s.configMu.Unlock()
}

func (s *Server) getLatestKeyframe() []byte {
	s.configMu.RLock()
	f := s.latestKeyframe
	s.configMu.RUnlock()
	return f
}

// SelfDiscoveryPacket returns a live DiscoveryPacket reflecting current streaming and control states.
func (s *Server) SelfDiscoveryPacket() protocol.DiscoveryPacket {
	s.hubMu.RLock()
	streaming := s.publisher != nil
	s.hubMu.RUnlock()

	controlEnabled := s.cfg.Input.Enabled()
	caps := s.capabilities(controlEnabled)

	return protocol.DiscoveryPacket{
		Type:            protocol.DiscoveryTypeAnnounce,
		ProtocolVersion: protocol.ProtocolVersion,
		DeviceID:        s.cfg.DeviceID,
		DeviceName:      s.getDeviceName(),
		DeviceType:      protocol.DeviceTypePC,
		HTTPPort:        s.cfg.HTTPPort,
		Capabilities:    caps,
		Streaming:       streaming,
		ControlEnabled:  controlEnabled,
		TimestampMs:     time.Now().UnixMilli(),
	}
}

func (s *Server) capabilities(controlEnabled bool) []string {
	caps := []string{
		protocol.CapCastSend,
		protocol.CapCastReceive,
		protocol.CapAppHandoff,
	}
	if controlEnabled {
		caps = append(caps, protocol.CapRemoteControl)
	}
	return caps
}

// ---- Security Middlewares: DNS Rebinding, Origin Guard, Local Admin ----

func extractHostAndPort(hostport string) (host string, port string) {
	hp := strings.TrimSpace(hostport)
	if hp == "" {
		return "", ""
	}
	if h, p, err := net.SplitHostPort(hp); err == nil {
		return strings.Trim(strings.ToLower(h), "[]"), p
	}
	// Bare IPv6 bracketed without port, e.g. "[::1]"
	if strings.HasPrefix(hp, "[") && strings.HasSuffix(hp, "]") {
		return strings.ToLower(strings.Trim(hp, "[]")), ""
	}
	return strings.ToLower(hp), ""
}

func isPrivateOrLocalIP(ip net.IP) bool {
	if ip == nil {
		return false
	}
	return ip.IsLoopback() || ip.IsPrivate() || ip.IsLinkLocalUnicast()
}

func (s *Server) isAllowedServerHost(hostname string) bool {
	h := strings.TrimSpace(strings.ToLower(hostname))
	if h == "" {
		return false
	}
	if h == "127.0.0.1" || h == "localhost" || h == "::1" {
		return true
	}
	if s.cfg.LanIPFunc != nil {
		if lanIP := strings.TrimSpace(strings.ToLower(s.cfg.LanIPFunc())); lanIP != "" && h == lanIP {
			return true
		}
	}
	for _, extra := range s.cfg.AllowedHosts {
		eh, _ := extractHostAndPort(extra)
		if eh != "" && h == eh {
			return true
		}
	}
	reqIP := net.ParseIP(h)
	if reqIP != nil {
		if reqIP.IsLoopback() {
			return true
		}
		if addrs, err := net.InterfaceAddrs(); err == nil {
			for _, addr := range addrs {
				var ifIP net.IP
				switch v := addr.(type) {
				case *net.IPNet:
					ifIP = v.IP
				case *net.IPAddr:
					ifIP = v.IP
				}
				if ifIP != nil && ifIP.Equal(reqIP) {
					return true
				}
			}
		}
	}
	return false
}

func (s *Server) hostCheckMiddleware(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hostname, _ := extractHostAndPort(r.Host)
		if !s.isAllowedServerHost(hostname) {
			writeJSON(w, http.StatusMisdirectedRequest, map[string]any{
				"ok":    false,
				"error": "invalid Host header",
			})
			return
		}
		next.ServeHTTP(w, r)
	})
}

func (s *Server) isAllowedCrossOrigin(originURL *url.URL, reqHost string) bool {
	if originURL == nil || (originURL.Scheme != "http" && originURL.Scheme != "https") {
		return false
	}
	if strings.EqualFold(originURL.Host, reqHost) {
		return true
	}
	origHost, origPort := extractHostAndPort(originURL.Host)
	_, reqPort := extractHostAndPort(reqHost)

	// Allow loopback/LAN origins ONLY when targeting the same port as this service (e.g. LAN peer console).
	expectedPort := reqPort
	if expectedPort == "" {
		expectedPort = strconv.Itoa(s.cfg.HTTPPort)
	}
	if origPort == "" {
		if originURL.Scheme == "https" {
			origPort = "443"
		} else {
			origPort = "80"
		}
	}
	portMatches := origPort == expectedPort || origPort == strconv.Itoa(s.cfg.HTTPPort)
	if !portMatches {
		return false
	}
	if origHost == "localhost" {
		return true
	}
	if ip := net.ParseIP(origHost); ip != nil && isPrivateOrLocalIP(ip) {
		return true
	}
	return s.isAllowedServerHost(origHost)
}

func (s *Server) apiOriginGuard(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		origin := strings.TrimSpace(r.Header.Get("Origin"))
		if origin != "" {
			u, err := url.Parse(origin)
			if err != nil || !s.isAllowedCrossOrigin(u, r.Host) {
				writeJSON(w, http.StatusForbidden, map[string]any{
					"ok":    false,
					"error": "origin not allowed",
				})
				return
			}
			// Only emit reflected CORS headers for validated cross-origin LAN requests; NEVER wildcard *.
			if !strings.EqualFold(u.Host, r.Host) {
				w.Header().Set("Access-Control-Allow-Origin", origin)
				w.Header().Add("Vary", "Origin")
				w.Header().Set("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS")
				w.Header().Set("Access-Control-Allow-Headers", "Content-Type, X-Cast-Token, X-File-Name, X-Source-Device")
				w.Header().Set("Access-Control-Expose-Headers", "Content-Disposition, Content-Length, Content-Range, Accept-Ranges")
			}
			if r.Method == http.MethodOptions {
				w.WriteHeader(http.StatusNoContent)
				return
			}
		} else if r.Method == http.MethodOptions {
			w.WriteHeader(http.StatusNoContent)
			return
		}
		next(w, r)
	}
}

func (s *Server) checkWSOrigin(r *http.Request) bool {
	origin := strings.TrimSpace(r.Header.Get("Origin"))
	if origin == "" {
		// Native Android/desktop clients omit Origin header.
		return true
	}
	u, err := url.Parse(origin)
	if err != nil {
		return false
	}
	return s.isAllowedCrossOrigin(u, r.Host)
}

func (s *Server) hasValidAdminAuth(r *http.Request) bool {
	if !isLoopbackRemoteAddr(r.RemoteAddr) {
		return false
	}
	if cookie, err := r.Cookie(AdminCookieName); err == nil {
		if subtle.ConstantTimeCompare([]byte(cookie.Value), []byte(s.adminToken)) == 1 {
			return true
		}
	}
	if hdr := strings.TrimSpace(r.Header.Get(AdminTokenHeader)); hdr != "" {
		if subtle.ConstantTimeCompare([]byte(hdr), []byte(s.adminToken)) == 1 {
			return true
		}
	}
	return false
}

func (s *Server) requireLocalAdmin(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		// 1. Must be loopback remote IP.
		if !isLoopbackRemoteAddr(r.RemoteAddr) {
			writeJSON(w, http.StatusForbidden, map[string]any{
				"ok":    false,
				"error": "endpoint is restricted to local loopback connections",
			})
			return
		}
		// 2. Must have valid qc_admin cookie or X-Admin-Token header.
		if !s.hasValidAdminAuth(r) {
			writeJSON(w, http.StatusUnauthorized, map[string]any{
				"ok":    false,
				"error": "local admin authentication required",
			})
			return
		}
		// 3. For state-changing requests: enforce JSON Content-Type + strict Fetch metadata + same-host Origin.
		if r.Method == http.MethodPost || r.Method == http.MethodPut || r.Method == http.MethodDelete {
			ct := strings.TrimSpace(r.Header.Get("Content-Type"))
			mediaType, _, err := mime.ParseMediaType(ct)
			if err != nil || !strings.EqualFold(mediaType, "application/json") {
				writeJSON(w, http.StatusUnsupportedMediaType, map[string]any{
					"ok":    false,
					"error": "Content-Type must be application/json",
				})
				return
			}
			if secFetch := strings.TrimSpace(strings.ToLower(r.Header.Get("Sec-Fetch-Site"))); secFetch != "" {
				if secFetch != "same-origin" && secFetch != "none" {
					writeJSON(w, http.StatusForbidden, map[string]any{
						"ok":    false,
						"error": "cross-site request blocked",
					})
					return
				}
			}
			if origin := strings.TrimSpace(r.Header.Get("Origin")); origin != "" {
				u, err := url.Parse(origin)
				if err != nil || !strings.EqualFold(u.Host, r.Host) {
					writeJSON(w, http.StatusForbidden, map[string]any{
						"ok":    false,
						"error": "cross-origin admin request blocked",
					})
					return
				}
			}
		}
		next(w, r)
	}
}

func extractRemoteIP(remoteAddr string) string {
	host := remoteAddr
	if h, _, err := net.SplitHostPort(remoteAddr); err == nil {
		host = h
	}
	return strings.Trim(host, "[]")
}

func isLoopbackRemoteAddr(remoteAddr string) bool {
	ip := net.ParseIP(extractRemoteIP(remoteAddr))
	return ip != nil && ip.IsLoopback()
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func (s *Server) hubCounts() (streaming bool, publishers int, viewers int, info *protocol.StreamStartPayload) {
	s.hubMu.RLock()
	defer s.hubMu.RUnlock()
	if s.publisher != nil {
		streaming = true
		publishers = 1
	}
	for c := range s.clients {
		c.mu.RLock()
		if c.authenticated && c.role == protocol.RoleViewer {
			viewers++
		}
		c.mu.RUnlock()
	}
	if s.streamInfo != nil {
		cp := *s.streamInfo
		info = &cp
	}
	return
}

// ---- HTTP Handlers ----

func (s *Server) handleInfo(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	streaming, publishers, viewers, streamInfo := s.hubCounts()
	controlEnabled := s.cfg.Input.Enabled()
	isLocal := isLoopbackRemoteAddr(r.RemoteAddr)

	// Security: /api/info MUST NEVER expose pin or pinExpiresAtMs to anyone.
	resp := map[string]any{
		"deviceId":        s.cfg.DeviceID,
		"deviceName":      s.getDeviceName(),
		"deviceType":      protocol.DeviceTypePC,
		"protocolVersion": protocol.ProtocolVersion,
		"version":         buildinfo.Version,
		"buildNumber":     buildinfo.BuildNumber,
		"httpPort":        s.cfg.HTTPPort,
		"lanIp":           s.cfg.LanIPFunc(),
		"streaming":       streaming,
		"controlEnabled":  controlEnabled,
		"publisherCount":  publishers,
		"viewerCount":     viewers,
		"capabilities":    s.capabilities(controlEnabled),
		"streamInfo":      streamInfo,
		"isLocal":         isLocal,
		"requireApproval": s.cfg.Pairing.ApprovalRequired(),
	}
	writeJSON(w, http.StatusOK, resp)
}

func (s *Server) handleAbout(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	licenseName := strings.TrimSpace(buildinfo.LicenseName)
	if licenseName == "" {
		licenseName = "MIT"
	}
	feedbackURL := strings.TrimSpace(buildinfo.FeedbackURL)
	feedbackText := "导出本地日志后发给开发者"
	feedbackChannels := []map[string]string{
		{
			"label": "日志反馈",
			"value": feedbackText,
		},
	}
	if feedbackURL != "" {
		feedbackChannels = append(feedbackChannels, map[string]string{
			"label": "反馈地址",
			"value": feedbackURL,
		})
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":          true,
		"appName":     "星链投屏 (QuestLinkCast)",
		"version":     buildinfo.Version,
		"buildNumber": buildinfo.BuildNumber,
		"commit":      buildinfo.Commit,
		"buildMode":   buildinfo.BuildMode,
		"license":     licenseName,
		"openSourceNotices": []map[string]string{
			{
				"name":    "QuestLinkCast",
				"license": licenseName,
				"note":    "Distributed under the MIT License.",
			},
			{
				"name":    "Go Standard Library",
				"license": "BSD-3-Clause",
				"note":    "Desktop Agent 100% pure Go standard library, zero third-party Go dependencies.",
			},
			{
				"name":    "WebCodecs & Web Audio API",
				"license": "W3C Standard",
				"note":    "Browser-native H.264 hardware decoding and 48kHz PCM playback with zero JS dependencies.",
			},
		},
		"privacyPolicy":    "星链投屏所有画面流、音频、剪贴板与文件快传均仅在本地局域网点对点直连传输，不上传任何用户画面、剪贴板或个人数据至云端服务器。导出的本地诊断日志已自动脱敏，不包含配对码或会话令牌。",
		"feedbackUrl":      feedbackURL,
		"feedbackText":     feedbackText,
		"feedbackChannels": feedbackChannels,
	})
}

func (s *Server) handleAdminUpdateCheck(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	// Security: NEVER accept arbitrary ?url= query overrides (prevents SSRF).
	// Only read manifest URL from persisted host settings or build-time DefaultUpdateURL.
	manifestURL := s.effectiveUpdateManifestURL()
	checkCtx, cancel := context.WithTimeout(r.Context(), 10*time.Second)
	defer cancel()

	res, err := updater.Check(checkCtx, manifestURL, buildinfo.Version, buildinfo.BuildNumberInt())
	if err != nil {
		s.logf("update check failed for %q: %v", manifestURL, err)
		writeJSON(w, http.StatusBadGateway, map[string]any{
			"ok":              false,
			"error":           err.Error(),
			"currentVersion":  buildinfo.Version,
			"currentBuild":    buildinfo.BuildNumberInt(),
			"updateAvailable": false,
		})
		return
	}
	s.cfgMu.Lock()
	cp := res
	s.lastUpdateCheck = &cp
	s.cfgMu.Unlock()
	s.logf("update check complete: configured=%v updateAvailable=%v", res.Configured, res.UpdateAvailable)

	writeJSON(w, http.StatusOK, map[string]any{
		"ok":              true,
		"configured":      res.Configured,
		"currentVersion":  res.CurrentVersion,
		"currentBuild":    res.CurrentBuild,
		"updateAvailable": res.UpdateAvailable,
		"latest":          res.Latest,
		"downloadUrl":     res.DownloadURL,
		"sha256":          res.SHA256,
		"releaseNotes":    res.ReleaseNotes,
		"mandatory":       res.Mandatory,
		"checkedAtMs":     res.CheckedAtMs,
		"message":         res.Message,
	})
}

func (s *Server) handleAdminLogsExport(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	meta := map[string]string{
		"AppName":     "QuestLinkCast Desktop",
		"Version":     buildinfo.Version,
		"BuildNumber": buildinfo.BuildNumber,
		"Commit":      buildinfo.Commit,
		"BuildMode":   buildinfo.BuildMode,
		"DeviceID":    s.cfg.DeviceID,
		"DeviceName":  s.getDeviceName(),
		"HTTPPort":    strconv.Itoa(s.cfg.HTTPPort),
	}
	text := s.diagLogger.ExportText(meta)
	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	w.Header().Set("Content-Disposition", `attachment; filename="questcast-desktop-logs.txt"`)
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write([]byte(text))
}

func (s *Server) handleAdminSettings(w http.ResponseWriter, r *http.Request) {
	switch r.Method {
	case http.MethodGet:
		var cur settings.Settings
		if s.cfg.Settings != nil {
			cur = s.cfg.Settings.Get()
		} else {
			cur = settings.DefaultSettings(s.getDeviceName())
			cur.UpdateManifestURL = s.effectiveUpdateManifestURL()
		}
		cur.DeviceName = s.getDeviceName()
		if cur.DownloadsDir == "" && s.cfg.Files != nil {
			cur.DownloadsDir = s.cfg.Files.Dir()
		}
		writeJSON(w, http.StatusOK, map[string]any{
			"ok":       true,
			"settings": cur,
		})

	case http.MethodPost:
		var patch struct {
			DeviceName          *string `json:"deviceName"`
			QualityPreset       *string `json:"qualityPreset"`
			CodecMode           *string `json:"codecMode"`
			AutoReconnect       *bool   `json:"autoReconnect"`
			BackgroundResident  *bool   `json:"backgroundResident"`
			AutoStart           *bool   `json:"autoStart"`
			Language            *string `json:"language"`
			UpdateManifestURL   *string `json:"updateManifestUrl"`
			DownloadsDir        *string `json:"downloadsDir"`
			OnboardingCompleted *bool   `json:"onboardingCompleted"`
		}
		if err := json.NewDecoder(io.LimitReader(r.Body, 16*1024)).Decode(&patch); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "invalid JSON body"})
			return
		}

		var appliedDownloadsDir string
		if patch.DownloadsDir != nil && s.cfg.Files != nil {
			if err := s.cfg.Files.SetDir(*patch.DownloadsDir); err != nil {
				writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "invalid downloadsDir: " + err.Error()})
				return
			}
			appliedDownloadsDir = s.cfg.Files.Dir()
		}

		var autoStartErr error
		if patch.AutoStart != nil && s.cfg.OnAutoStartChange != nil {
			autoStartErr = s.cfg.OnAutoStartChange(*patch.AutoStart)
			if autoStartErr != nil {
				s.logf("autostart update (%v) warning: %v", *patch.AutoStart, autoStartErr)
			}
		}

		var updated settings.Settings
		if s.cfg.Settings != nil {
			var err error
			updated, err = s.cfg.Settings.Update(func(st *settings.Settings) {
				if patch.DeviceName != nil && strings.TrimSpace(*patch.DeviceName) != "" {
					st.DeviceName = strings.TrimSpace(*patch.DeviceName)
				}
				if patch.QualityPreset != nil {
					st.QualityPreset = *patch.QualityPreset
				}
				if patch.CodecMode != nil {
					st.CodecMode = *patch.CodecMode
				}
				if patch.AutoReconnect != nil {
					st.AutoReconnect = *patch.AutoReconnect
				}
				if patch.BackgroundResident != nil {
					st.BackgroundResident = *patch.BackgroundResident
				}
				if patch.AutoStart != nil && autoStartErr == nil {
					st.AutoStart = *patch.AutoStart
				}
				if patch.Language != nil {
					st.Language = *patch.Language
				}
				if patch.UpdateManifestURL != nil {
					st.UpdateManifestURL = strings.TrimSpace(*patch.UpdateManifestURL)
				}
				if patch.DownloadsDir != nil {
					st.DownloadsDir = appliedDownloadsDir
				}
				if patch.OnboardingCompleted != nil {
					st.OnboardingCompleted = *patch.OnboardingCompleted
				}
			})
			if err != nil {
				writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": err.Error()})
				return
			}
		} else {
			updated = settings.DefaultSettings(s.getDeviceName())
			if patch.DeviceName != nil && strings.TrimSpace(*patch.DeviceName) != "" {
				updated.DeviceName = strings.TrimSpace(*patch.DeviceName)
			}
			if patch.QualityPreset != nil {
				updated.QualityPreset = *patch.QualityPreset
			}
			if patch.CodecMode != nil {
				updated.CodecMode = *patch.CodecMode
			}
			if patch.AutoReconnect != nil {
				updated.AutoReconnect = *patch.AutoReconnect
			}
			if patch.BackgroundResident != nil {
				updated.BackgroundResident = *patch.BackgroundResident
			}
			if patch.AutoStart != nil && autoStartErr == nil {
				updated.AutoStart = *patch.AutoStart
			}
			if patch.Language != nil {
				updated.Language = *patch.Language
			}
			if patch.UpdateManifestURL != nil {
				updated.UpdateManifestURL = strings.TrimSpace(*patch.UpdateManifestURL)
			}
			if patch.DownloadsDir != nil {
				updated.DownloadsDir = appliedDownloadsDir
			}
			if patch.OnboardingCompleted != nil {
				updated.OnboardingCompleted = *patch.OnboardingCompleted
			}
		}
		if updated.DownloadsDir == "" && s.cfg.Files != nil {
			updated.DownloadsDir = s.cfg.Files.Dir()
		}

		nameChanged := updated.DeviceName != "" && updated.DeviceName != s.getDeviceName()
		if nameChanged {
			s.setDeviceName(updated.DeviceName)
			s.broadcastStatusUpdate()
		}
		s.logf("settings updated: deviceName=%q quality=%s codec=%s lang=%s autoStart=%v downloadsDir=%q",
			updated.DeviceName, updated.QualityPreset, updated.CodecMode, updated.Language, updated.AutoStart, updated.DownloadsDir)

		resp := map[string]any{
			"ok":       true,
			"settings": updated,
		}
		if autoStartErr != nil {
			resp["autoStartWarning"] = autoStartErr.Error()
		}
		writeJSON(w, http.StatusOK, resp)

	default:
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
	}
}

func (s *Server) handleAdminDevices(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	trusted := s.cfg.Pairing.ListTrustedDevices()

	discByID := make(map[string]protocol.PeerInfo)
	if s.cfg.Discovery != nil {
		for _, p := range s.cfg.Discovery.Peers() {
			if id := strings.TrimSpace(p.DeviceID); id != "" {
				discByID[id] = p
			}
		}
	}

	wsConnectedByID := make(map[string]bool)
	s.hubMu.RLock()
	for c := range s.clients {
		authed, _, isLocalAdmin := c.authInfo()
		if !authed || isLocalAdmin {
			continue
		}
		if id := strings.TrimSpace(c.deviceIDValue()); id != "" {
			wsConnectedByID[id] = true
		}
	}
	s.hubMu.RUnlock()

	items := make([]map[string]any, 0, len(trusted))
	onlineCount := 0
	for _, td := range trusted {
		connected := wsConnectedByID[td.DeviceID]
		peer, inDisc := discByID[td.DeviceID]
		online := inDisc || connected
		if online {
			onlineCount++
		}
		effIP := td.LastIP
		if inDisc && strings.TrimSpace(peer.IP) != "" {
			effIP = peer.IP
		}
		effPort := td.HttpPort
		if inDisc && peer.HTTPPort > 0 {
			effPort = peer.HTTPPort
		} else if effPort <= 0 {
			effPort = protocol.DefaultHTTPPort
		}
		items = append(items, map[string]any{
			"deviceId":         td.DeviceID,
			"originalName":     td.OriginalName,
			"customName":       td.CustomName,
			"displayName":      td.DisplayName(),
			"deviceType":       td.DeviceType,
			"lastIp":           effIP,
			"httpPort":         effPort,
			"fingerprint":      td.Fingerprint,
			"pairedAtMs":       td.PairedAtMs,
			"lastSeenMs":       td.LastSeenMs,
			"allowControl":     td.AllowControl,
			"online":           online,
			"connected":        connected,
			"streaming":        inDisc && peer.Streaming,
			"canDirectConnect": td.OutboundSecret != "",
		})
	}

	writeJSON(w, http.StatusOK, map[string]any{
		"ok":           true,
		"devices":      items,
		"trustedCount": len(items),
		"onlineCount":  onlineCount,
	})
}

func (s *Server) handleAdminDevicesRename(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	var req struct {
		DeviceID   string `json:"deviceId"`
		CustomName string `json:"customName"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 8192)).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "invalid JSON body"})
		return
	}
	if strings.TrimSpace(req.DeviceID) == "" {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "missing deviceId"})
		return
	}
	td, ok := s.cfg.Pairing.RenameTrustedDevice(req.DeviceID, req.CustomName)
	if !ok {
		writeJSON(w, http.StatusNotFound, map[string]any{"ok": false, "error": "trusted device not found"})
		return
	}
	s.logf("renamed trusted device %s -> %q", td.DeviceID, td.CustomName)
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":     true,
		"device": td,
	})
}

func (s *Server) handleAdminDevicesUntrust(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	var req struct {
		DeviceID string `json:"deviceId"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 8192)).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "invalid JSON body"})
		return
	}
	devID := strings.TrimSpace(req.DeviceID)
	if devID == "" {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "missing deviceId"})
		return
	}
	revokedTokens, existed := s.cfg.Pairing.UntrustDevice(devID)
	if !existed {
		writeJSON(w, http.StatusNotFound, map[string]any{"ok": false, "error": "trusted device not found"})
		return
	}
	s.disconnectWSByDeviceID(devID, revokedTokens)
	s.logf("untrusted device %s (revoked %d active sessions)", devID, len(revokedTokens))
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":              true,
		"deviceId":        devID,
		"revokedSessions": len(revokedTokens),
	})
}

func (s *Server) handleAdminSystem(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	autoStart := false
	if s.cfg.Settings != nil {
		autoStart = s.cfg.Settings.Get().AutoStart
	} else if runtime.GOOS == "windows" {
		if enabled, err := syswin.IsAutoStartEnabled(); err == nil {
			autoStart = enabled
		}
	}
	info := syswin.BuildSystemInfo(
		s.cfg.HTTPPort,
		s.cfg.DiscoveryPort,
		s.cfg.ExecutablePath,
		autoStart,
		s.cfg.TrayActive,
		s.cfg.SingleInstance,
	)
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":     true,
		"system": info,
	})
}

func (s *Server) handleAdminPin(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	pin, exp := s.cfg.Pairing.CurrentPIN()
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":             true,
		"pin":            pin,
		"pinExpiresAtMs": exp.UnixMilli(),
	})
}

func (s *Server) handleAdminSession(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	var req struct {
		ClientID   string `json:"clientId"`
		ClientName string `json:"clientName"`
	}
	raw, _ := io.ReadAll(io.LimitReader(r.Body, 4096))
	if len(strings.TrimSpace(string(raw))) > 0 {
		if err := json.Unmarshal(raw, &req); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "invalid JSON body"})
			return
		}
	}
	if strings.TrimSpace(req.ClientName) == "" {
		req.ClientName = s.getDeviceName() + " (本机控制台)"
	}
	sess := s.cfg.Pairing.IssueLocalSession(req.ClientID, req.ClientName, extractRemoteIP(r.RemoteAddr))
	expMs := int64(0)
	if !sess.ExpiresAt.IsZero() {
		expMs = sess.ExpiresAt.UnixMilli()
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":           true,
		"sessionToken": sess.Token,
		"tokenId":      sess.TokenID,
		"expiresAtMs":  expMs,
		"permissions":  sess.Permissions,
	})
}

func (s *Server) handleAdminSessions(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	sessions := s.cfg.Pairing.ListSessions()
	items := make([]map[string]any, 0, len(sessions))
	for _, sess := range sessions {
		expMs := int64(0)
		if !sess.ExpiresAt.IsZero() {
			expMs = sess.ExpiresAt.UnixMilli()
		}
		items = append(items, map[string]any{
			"tokenId":        sess.TokenID,
			"clientId":       sess.ClientID,
			"clientName":     sess.ClientName,
			"clientType":     sess.ClientType,
			"clientIp":       sess.ClientIP,
			"permissions":    sess.Permissions,
			"createdAtMs":    sess.CreatedAt.UnixMilli(),
			"expiresAtMs":    expMs,
			"lastActiveAtMs": sess.LastActiveAt.UnixMilli(),
			"isLocal":        sess.IsLocal,
		})
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":       true,
		"sessions": items,
	})
}

func (s *Server) handleAdminSessionsRevoke(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	var req struct {
		Token   string `json:"token"`
		TokenID string `json:"tokenId"`
		All     bool   `json:"all"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 8192)).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "invalid JSON body"})
		return
	}

	if req.All {
		s.cfg.Pairing.RevokeAll()
		s.disconnectWSByToken("", true)
		s.logf("PAIR revoke all active sessions")
		writeJSON(w, http.StatusOK, map[string]any{"ok": true, "revokedAll": true})
		return
	}

	revokedToken := strings.TrimSpace(req.Token)
	ok := false
	if revokedToken != "" {
		ok = s.cfg.Pairing.RevokeToken(revokedToken)
	} else if tid := strings.TrimSpace(req.TokenID); tid != "" {
		revokedToken, ok = s.cfg.Pairing.RevokeByTokenID(tid)
	} else {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "specify token, tokenId, or all:true"})
		return
	}
	if !ok {
		writeJSON(w, http.StatusNotFound, map[string]any{"ok": false, "error": "session not found"})
		return
	}
	if revokedToken != "" {
		s.disconnectWSByToken(revokedToken, false)
	}
	s.logf("PAIR session revoked: tokenId=%q", strings.TrimSpace(req.TokenID))
	writeJSON(w, http.StatusOK, map[string]any{"ok": true})
}

func (s *Server) disconnectWSByToken(token string, all bool) {
	s.hubMu.RLock()
	targets := make([]*wsClient, 0)
	for c := range s.clients {
		if all {
			targets = append(targets, c)
			continue
		}
		_, cTok, _ := c.authInfo()
		if cTok != "" && subtle.ConstantTimeCompare([]byte(cTok), []byte(token)) == 1 {
			targets = append(targets, c)
		}
	}
	s.hubMu.RUnlock()

	for _, c := range targets {
		s.sendEnvelope(c, protocol.MsgAuthFail, "", map[string]any{
			"error": "session revoked",
		})
		c.closeWithCode(ws.ClosePolicyViolation, "session revoked")
	}
}

func (s *Server) disconnectWSByDeviceID(deviceID string, tokens []string) {
	s.hubMu.RLock()
	targets := make([]*wsClient, 0)
	for c := range s.clients {
		matched := false
		if deviceID != "" && c.deviceIDValue() == deviceID {
			matched = true
		}
		if !matched && len(tokens) > 0 {
			_, cTok, _ := c.authInfo()
			for _, tok := range tokens {
				if cTok != "" && subtle.ConstantTimeCompare([]byte(cTok), []byte(tok)) == 1 {
					matched = true
					break
				}
			}
		}
		if matched {
			targets = append(targets, c)
		}
	}
	s.hubMu.RUnlock()

	for _, c := range targets {
		s.sendEnvelope(c, protocol.MsgAuthFail, "", map[string]any{
			"error": "device untrusted",
		})
		c.closeWithCode(ws.ClosePolicyViolation, "device untrusted")
	}
}

func (s *Server) handleAdminPairPending(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":      true,
		"pending": s.cfg.Pairing.ListPending(),
	})
}

func (s *Server) handleAdminPairDecide(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	var req struct {
		RequestID    string `json:"requestId"`
		Approve      bool   `json:"approve"`
		GrantControl bool   `json:"grantControl"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 8192)).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "invalid JSON body"})
		return
	}
	reqID := strings.TrimSpace(req.RequestID)
	if reqID == "" {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "missing requestId"})
		return
	}
	var ok bool
	if req.Approve {
		ok = s.cfg.Pairing.Approve(reqID, req.GrantControl)
	} else {
		ok = s.cfg.Pairing.Deny(reqID)
	}
	if !ok {
		writeJSON(w, http.StatusNotFound, map[string]any{"ok": false, "error": "pending pairing request not found or expired"})
		return
	}
	s.logf("PAIR decision: reqId=%s approve=%v grantControl=%v", reqID, req.Approve, req.Approve && req.GrantControl)
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":           true,
		"requestId":    reqID,
		"approved":     req.Approve,
		"grantControl": req.Approve && req.GrantControl,
	})
}

func parseLANTarget(rawIP string, rawPort int) (string, int, error) {
	host := strings.TrimSpace(rawIP)
	port := rawPort
	if host == "" {
		return "", 0, errors.New("missing target ip")
	}
	// Strip scheme if user pasted http://...
	host = strings.TrimPrefix(strings.TrimPrefix(host, "http://"), "https://")
	if slash := strings.IndexByte(host, '/'); slash >= 0 {
		host = host[:slash]
	}
	if h, pStr, err := net.SplitHostPort(host); err == nil {
		host = h
		if port <= 0 {
			if parsedPort, pErr := strconv.Atoi(pStr); pErr == nil {
				port = parsedPort
			}
		}
	}
	host = strings.Trim(host, "[]")
	parsedIP := net.ParseIP(host)
	if parsedIP == nil || !isPrivateOrLocalIP(parsedIP) {
		return "", 0, errors.New("target ip must be a private or loopback LAN IP")
	}
	if port <= 0 {
		port = protocol.DefaultHTTPPort
	}
	if port < 1 || port > 65535 {
		return "", 0, errors.New("invalid target port")
	}
	return parsedIP.String(), port, nil
}

func (s *Server) handleAdminPairInitiate(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	var req struct {
		IP           string `json:"ip"`
		Port         int    `json:"port"`
		PeerDeviceID string `json:"peerDeviceId"`
		PeerName     string `json:"peerName"`
		PeerType     string `json:"peerType"`
		Mode         string `json:"mode"`
		PIN          string `json:"pin"`
		WantControl  *bool  `json:"wantControl"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 16*1024)).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "invalid JSON body"})
		return
	}
	targetIP, targetPort, err := parseLANTarget(req.IP, req.Port)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": err.Error()})
		return
	}

	wantControl := true
	if req.WantControl != nil {
		wantControl = *req.WantControl
	}
	pin := strings.TrimSpace(req.PIN)
	mode := strings.ToUpper(strings.TrimSpace(req.Mode))
	if mode == "" {
		if pin != "" {
			mode = "PIN"
		} else {
			mode = "ONE_TAP"
		}
	}
	if mode != "ONE_TAP" && mode != "PIN" {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "invalid mode (expected ONE_TAP or PIN)"})
		return
	}

	reciprocalSecret := pairing.GenerateDeviceSecret()
	outboundReq := protocol.PairRequest{
		Mode:                   mode,
		ClientID:               s.cfg.DeviceID,
		ClientName:             s.getDeviceName(),
		ClientType:             protocol.DeviceTypePC,
		ClientPort:             s.cfg.HTTPPort,
		PIN:                    pin,
		WantControl:            wantControl,
		ReciprocalDeviceSecret: reciprocalSecret,
	}
	bodyBytes, err := json.Marshal(outboundReq)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]any{"ok": false, "error": "failed to encode pair request"})
		return
	}

	targetURL := fmt.Sprintf("http://%s/api/pair/request", net.JoinHostPort(targetIP, strconv.Itoa(targetPort)))
	httpClient := &http.Client{Timeout: 35 * time.Second}
	outReq, err := http.NewRequestWithContext(r.Context(), http.MethodPost, targetURL, bytes.NewReader(bodyBytes))
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "invalid target url"})
		return
	}
	outReq.Header.Set("Content-Type", "application/json")

	resp, err := httpClient.Do(outReq)
	if err != nil {
		s.logf("PAIR initiate network error: target=%s:%d err=%v", targetIP, targetPort, err)
		writeJSON(w, http.StatusBadGateway, map[string]any{
			"ok":    false,
			"error": "无法连接目标设备，请确认对方已打开星链投屏且在同一局域网",
		})
		return
	}
	defer resp.Body.Close()

	var remoteResp protocol.PairResponse
	_ = json.NewDecoder(io.LimitReader(resp.Body, 64*1024)).Decode(&remoteResp)

	if resp.StatusCode == http.StatusTooManyRequests || remoteResp.RateLimited {
		writeJSON(w, http.StatusTooManyRequests, map[string]any{
			"ok":           false,
			"rateLimited":  true,
			"retryAfterMs": remoteResp.RetryAfterMs,
			"error":        remoteResp.Error,
		})
		return
	}
	if resp.StatusCode != http.StatusOK || !remoteResp.OK {
		errMsg := remoteResp.Error
		if errMsg == "" {
			errMsg = fmt.Sprintf("目标设备拒绝或未确认配对 (HTTP %d)", resp.StatusCode)
		}
		status := http.StatusUnauthorized
		if resp.StatusCode >= 400 && resp.StatusCode < 500 {
			status = resp.StatusCode
		}
		writeJSON(w, status, map[string]any{
			"ok":    false,
			"code":  remoteResp.Code,
			"error": errMsg,
		})
		return
	}

	peerID := strings.TrimSpace(remoteResp.DeviceID)
	if peerID == "" {
		peerID = strings.TrimSpace(req.PeerDeviceID)
	}
	if peerID == "" {
		peerID = fmt.Sprintf("peer-%s-%d", targetIP, targetPort)
	}
	peerName := strings.TrimSpace(remoteResp.DeviceName)
	if peerName == "" {
		peerName = strings.TrimSpace(req.PeerName)
	}
	if peerName == "" {
		peerName = targetIP
	}
	peerType := strings.TrimSpace(remoteResp.DeviceType)
	if peerType == "" {
		peerType = strings.TrimSpace(req.PeerType)
	}
	if peerType == "" {
		peerType = protocol.DeviceTypePhone
	}
	grantedControl := wantControl
	if len(remoteResp.Permissions) > 0 {
		grantedControl = false
		for _, p := range remoteResp.Permissions {
			if p == protocol.CapRemoteControl {
				grantedControl = true
				break
			}
		}
	}

	s.cfg.Pairing.RegisterMutualOutbound(
		peerID,
		peerName,
		peerType,
		targetIP,
		targetPort,
		remoteResp.DeviceSecret,
		remoteResp.SessionToken,
		reciprocalSecret,
		grantedControl,
	)
	s.logf("PAIR initiated succeeded: peer=%q (%s) ip=%s:%d mode=%s", peerName, peerID, targetIP, targetPort, mode)
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":           true,
		"deviceId":     peerID,
		"deviceName":   peerName,
		"deviceType":   peerType,
		"ip":           targetIP,
		"port":         targetPort,
		"sessionToken": remoteResp.SessionToken,
		"permissions":  remoteResp.Permissions,
	})
}

func (s *Server) handleAdminPeerToken(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	var req struct {
		DeviceID     string `json:"deviceId"`
		IP           string `json:"ip"`
		Port         int    `json:"port"`
		ForceRefresh bool   `json:"forceRefresh"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 8192)).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "invalid JSON body"})
		return
	}

	var td pairing.TrustedDevice
	found := false
	if id := strings.TrimSpace(req.DeviceID); id != "" {
		td, found = s.cfg.Pairing.GetTrustedDevice(id)
	}
	if !found && strings.TrimSpace(req.IP) != "" {
		if cleanIP, _, err := parseLANTarget(req.IP, req.Port); err == nil {
			td, found = s.cfg.Pairing.FindTrustedByIP(cleanIP)
		}
	}
	if !found || strings.TrimSpace(td.OutboundSecret) == "" {
		writeJSON(w, http.StatusNotFound, map[string]any{
			"ok":              false,
			"requiresPairing": true,
			"error":           "设备尚未配对",
		})
		return
	}

	rawIP := strings.TrimSpace(req.IP)
	rawPort := req.Port
	if (rawIP == "" || rawPort <= 0) && s.cfg.Discovery != nil {
		for _, p := range s.cfg.Discovery.Peers() {
			if p.DeviceID == td.DeviceID {
				if rawIP == "" {
					rawIP = p.IP
				}
				if rawPort <= 0 && p.HTTPPort > 0 {
					rawPort = p.HTTPPort
				}
				break
			}
		}
	}
	if rawIP == "" {
		rawIP = td.LastIP
	}
	if rawPort <= 0 {
		rawPort = td.HttpPort
	}
	if rawPort <= 0 {
		rawPort = protocol.DefaultHTTPPort
	}

	if !req.ForceRefresh && strings.TrimSpace(td.OutboundToken) != "" {
		writeJSON(w, http.StatusOK, map[string]any{
			"ok":           true,
			"sessionToken": td.OutboundToken,
			"deviceId":     td.DeviceID,
			"deviceName":   td.DisplayName(),
			"deviceType":   td.DeviceType,
			"ip":           rawIP,
			"port":         rawPort,
		})
		return
	}

	targetIP, targetPort, err := parseLANTarget(rawIP, rawPort)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": err.Error()})
		return
	}

	authPayload := map[string]any{
		"deviceId":     s.cfg.DeviceID,
		"clientId":     s.cfg.DeviceID,
		"deviceSecret": td.OutboundSecret,
		"clientName":   s.getDeviceName(),
		"clientType":   protocol.DeviceTypePC,
		"wantControl":  true,
	}
	bodyBytes, err := json.Marshal(authPayload)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]any{"ok": false, "error": "failed to encode auth request"})
		return
	}

	targetURL := fmt.Sprintf("http://%s/api/pair/auth-device", net.JoinHostPort(targetIP, strconv.Itoa(targetPort)))
	httpClient := &http.Client{Timeout: 10 * time.Second}
	outReq, err := http.NewRequestWithContext(r.Context(), http.MethodPost, targetURL, bytes.NewReader(bodyBytes))
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "invalid target url"})
		return
	}
	outReq.Header.Set("Content-Type", "application/json")

	resp, err := httpClient.Do(outReq)
	if err != nil {
		s.logf("PAIR peer token refresh failed: peer=%s target=%s:%d err=%v", td.DeviceID, targetIP, targetPort, err)
		writeJSON(w, http.StatusBadGateway, map[string]any{
			"ok":    false,
			"error": "无法连接目标设备，请确认对方在线且在同一局域网",
		})
		return
	}
	defer resp.Body.Close()

	var remoteResp protocol.PairResponse
	_ = json.NewDecoder(io.LimitReader(resp.Body, 32*1024)).Decode(&remoteResp)

	if resp.StatusCode == http.StatusUnauthorized {
		revokedTokens, _ := s.cfg.Pairing.UntrustDevice(td.DeviceID)
		s.disconnectWSByDeviceID(td.DeviceID, revokedTokens)
		s.logf("PAIR peer rejected outbound secret (401), untrusted locally: peer=%s", td.DeviceID)
		writeJSON(w, http.StatusUnauthorized, map[string]any{
			"ok":              false,
			"requiresPairing": true,
			"untrusted":       true,
			"code":            "DEVICE_UNTRUSTED",
			"error":           "对方已取消信任，请重新配对",
		})
		return
	}
	if resp.StatusCode != http.StatusOK || !remoteResp.OK || strings.TrimSpace(remoteResp.SessionToken) == "" {
		errMsg := remoteResp.Error
		if errMsg == "" {
			errMsg = fmt.Sprintf("获取远端会话失败 (HTTP %d)", resp.StatusCode)
		}
		writeJSON(w, http.StatusBadGateway, map[string]any{
			"ok":    false,
			"error": errMsg,
		})
		return
	}

	s.cfg.Pairing.UpdateOutboundSession(td.DeviceID, targetIP, targetPort, remoteResp.SessionToken)
	s.logf("PAIR peer token renewed: peer=%s target=%s:%d", td.DeviceID, targetIP, targetPort)
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":           true,
		"sessionToken": remoteResp.SessionToken,
		"deviceId":     td.DeviceID,
		"deviceName":   td.DisplayName(),
		"deviceType":   td.DeviceType,
		"ip":           targetIP,
		"port":         targetPort,
		"permissions":  remoteResp.Permissions,
	})
}

func (s *Server) handlePeers(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	peers := []protocol.PeerInfo{}
	if s.cfg.Discovery != nil {
		peers = s.cfg.Discovery.Peers()
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"peers": peers,
	})
}

func (s *Server) handlePairRequest(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	var req protocol.PairRequest
	if err := json.NewDecoder(io.LimitReader(r.Body, 16*1024)).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, protocol.PairResponse{OK: false, Error: "invalid JSON body"})
		return
	}
	clientIP := extractRemoteIP(r.RemoteAddr)
	s.logf("PAIR request: client=%q (%s) type=%s ip=%s wantControl=%v", req.ClientName, req.ClientID, req.ClientType, clientIP, req.WantControl)
	res := s.cfg.Pairing.PairWithContext(r.Context(), req, clientIP)
	if res.RateLimited {
		s.logf("PAIR rate-limited: client=%q ip=%s retryAfterMs=%d", req.ClientID, clientIP, res.RetryAfterMs)
		retrySec := (res.RetryAfterMs + 999) / 1000
		if retrySec < 1 {
			retrySec = 1
		}
		w.Header().Set("Retry-After", strconv.FormatInt(retrySec, 10))
		writeJSON(w, http.StatusTooManyRequests, res)
		return
	}
	if !res.OK {
		s.logf("PAIR failed: client=%q ip=%s err=%s", req.ClientID, clientIP, res.Error)
		writeJSON(w, http.StatusUnauthorized, res)
		return
	}
	if res.DeviceID == "" {
		res.DeviceID = s.cfg.DeviceID
	}
	if res.DeviceName == "" {
		res.DeviceName = s.getDeviceName()
	}
	if res.DeviceType == "" {
		res.DeviceType = protocol.DeviceTypePC
	}
	s.logf("PAIR succeeded: client=%q (%s) ip=%s perms=%v", req.ClientName, req.ClientID, clientIP, res.Permissions)
	writeJSON(w, http.StatusOK, res)
}

func (s *Server) handlePairAuthDevice(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	var req protocol.DeviceAuthRequest
	if err := json.NewDecoder(io.LimitReader(r.Body, 16*1024)).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, protocol.PairResponse{OK: false, Error: "invalid JSON body"})
		return
	}
	clientIP := extractRemoteIP(r.RemoteAddr)
	res := s.cfg.Pairing.AuthWithDeviceSecret(req, clientIP)
	if !res.OK {
		s.logf("PAIR auth-device rejected: deviceId=%q ip=%s code=%s", req.DeviceID, clientIP, res.Code)
		writeJSON(w, http.StatusUnauthorized, res)
		return
	}
	if res.DeviceID == "" {
		res.DeviceID = s.cfg.DeviceID
	}
	if res.DeviceName == "" {
		res.DeviceName = s.getDeviceName()
	}
	if res.DeviceType == "" {
		res.DeviceType = protocol.DeviceTypePC
	}
	s.logf("PAIR auth-device renewed: deviceId=%q client=%q ip=%s", req.DeviceID, req.ClientName, clientIP)
	writeJSON(w, http.StatusOK, res)
}

func (s *Server) authenticateRequest(r *http.Request) (pairing.Session, bool) {
	token := strings.TrimSpace(r.Header.Get("X-Cast-Token"))
	return s.cfg.Pairing.VerifyToken(token)
}

func (s *Server) authenticateRequestOrLocalAdmin(r *http.Request) (pairing.Session, bool) {
	if sess, ok := s.authenticateRequest(r); ok {
		return sess, true
	}
	if s.hasValidAdminAuth(r) {
		return pairing.Session{
			ClientID:    "local-admin",
			ClientName:  s.getDeviceName(),
			Permissions: []string{protocol.CapCastReceive, protocol.CapCastSend, protocol.CapAppHandoff, protocol.CapRemoteControl},
			IsLocal:     true,
		}, true
	}
	return pairing.Session{}, false
}

func (s *Server) handleApps(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	if _, ok := s.authenticateRequest(r); !ok {
		writeJSON(w, http.StatusUnauthorized, map[string]any{"ok": false, "error": "missing or invalid X-Cast-Token"})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":   true,
		"apps": s.cfg.Handoff.Apps(),
	})
}

type httpHandoffBody struct {
	Type         string          `json:"type"`
	Payload      json.RawMessage `json:"payload,omitempty"`
	URL          string          `json:"url,omitempty"`
	Title        string          `json:"title,omitempty"`
	Text         string          `json:"text,omitempty"`
	SourceDevice string          `json:"sourceDevice,omitempty"`
	PackageName  string          `json:"packageName,omitempty"`
	AppName      string          `json:"appName,omitempty"`
	AutoStart    bool            `json:"autoStartCast,omitempty"`
	DisplayMode  string          `json:"displayMode,omitempty"`
}

func (s *Server) handleHandoff(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	sess, ok := s.authenticateRequest(r)
	if !ok {
		writeJSON(w, http.StatusUnauthorized, map[string]any{"ok": false, "error": "missing or invalid X-Cast-Token"})
		return
	}

	var body httpHandoffBody
	if err := json.NewDecoder(io.LimitReader(r.Body, 512*1024)).Decode(&body); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "invalid JSON body"})
		return
	}

	ev, err := s.dispatchHandoff(body, sess.ClientName, nil)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{
			"ok":    false,
			"error": err.Error(),
			"event": ev,
		})
		return
	}
	resp := map[string]any{
		"ok":    true,
		"event": ev,
	}
	if ev.RequestedDisplayMode != "" {
		resp["requestedDisplayMode"] = ev.RequestedDisplayMode
		resp["effectiveDisplayMode"] = ev.EffectiveDisplayMode
	}
	writeJSON(w, http.StatusOK, resp)
}

func (s *Server) dispatchHandoff(body httpHandoffBody, fallbackSource string, sender *wsClient) (handoff.Event, error) {
	switch strings.ToUpper(strings.TrimSpace(body.Type)) {
	case protocol.MsgHandoffOpenURL:
		p := protocol.HandoffOpenUrlPayload{URL: body.URL, Title: body.Title}
		if len(body.Payload) > 0 {
			_ = json.Unmarshal(body.Payload, &p)
		}
		return s.cfg.Handoff.OpenURL(p, fallbackSource)

	case protocol.MsgHandoffClipboard:
		p := protocol.HandoffClipboardPayload{Text: body.Text, SourceDevice: body.SourceDevice}
		if len(body.Payload) > 0 {
			_ = json.Unmarshal(body.Payload, &p)
		}
		if p.SourceDevice == "" {
			p.SourceDevice = fallbackSource
		}
		ev, err := s.cfg.Handoff.SetClipboard(p)
		if err == nil {
			s.broadcastClipboard(p, sender)
		}
		return ev, err

	case protocol.MsgHandoffLaunchApp:
		p := protocol.HandoffLaunchAppPayload{
			PackageName:   body.PackageName,
			AppName:       body.AppName,
			AutoStartCast: body.AutoStart,
			DisplayMode:   body.DisplayMode,
		}
		if len(body.Payload) > 0 {
			_ = json.Unmarshal(body.Payload, &p)
		}
		return s.cfg.Handoff.LaunchApp(p, fallbackSource)

	default:
		return handoff.Event{}, fmt.Errorf("unsupported handoff type %q", body.Type)
	}
}

func (s *Server) handleHandoffHistory(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	if _, ok := s.authenticateRequestOrLocalAdmin(r); !ok {
		writeJSON(w, http.StatusUnauthorized, map[string]any{"ok": false, "error": "unauthorized"})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":      true,
		"history": s.cfg.Handoff.History(),
	})
}

func (s *Server) handleClipboard(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	if _, ok := s.authenticateRequestOrLocalAdmin(r); !ok {
		writeJSON(w, http.StatusUnauthorized, map[string]any{"ok": false, "error": "unauthorized"})
		return
	}
	text, src := s.cfg.Handoff.GetClipboard()
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":           true,
		"text":         text,
		"sourceDevice": src,
	})
}

func (s *Server) handleFileUpload(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	sess, ok := s.authenticateRequestOrLocalAdmin(r)
	if !ok {
		writeJSON(w, http.StatusUnauthorized, map[string]any{"ok": false, "error": "missing or invalid X-Cast-Token"})
		return
	}
	if s.cfg.Files == nil {
		writeJSON(w, http.StatusServiceUnavailable, map[string]any{"ok": false, "error": "file transfer store unavailable"})
		return
	}

	rawName := strings.TrimSpace(r.Header.Get("X-File-Name"))
	if rawName == "" {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "missing X-File-Name header"})
		return
	}
	fileName, err := url.PathUnescape(rawName)
	if err != nil {
		fileName = rawName
	}

	sourceDevice := strings.TrimSpace(r.Header.Get("X-Source-Device"))
	if sourceDevice != "" {
		if unescaped, uErr := url.PathUnescape(sourceDevice); uErr == nil {
			sourceDevice = unescaped
		}
	}
	if sourceDevice == "" {
		sourceDevice = sess.ClientName
	}

	totalBytes := r.ContentLength
	s.logf("FILE_UPLOAD started: name=%q from=%q totalBytes=%d", fileName, sourceDevice, totalBytes)
	s.broadcastFileProgress(protocol.FileTransferProgressPayload{
		FileName:      fileName,
		SourceDevice:  sourceDevice,
		Status:        "STARTED",
		ReceivedBytes: 0,
		TotalBytes:    totalBytes,
	})

	entry, err := s.cfg.Files.SaveStreamWithProgress(fileName, sourceDevice, r.Body, totalBytes, 0, func(received, total int64) {
		s.broadcastFileProgress(protocol.FileTransferProgressPayload{
			FileName:      fileName,
			SourceDevice:  sourceDevice,
			Status:        "PROGRESS",
			ReceivedBytes: received,
			TotalBytes:    total,
		})
	})
	if err != nil {
		s.logf("FILE_UPLOAD failed: name=%q from=%q err=%v", fileName, sourceDevice, err)
		s.broadcastFileProgress(protocol.FileTransferProgressPayload{
			FileName:     fileName,
			SourceDevice: sourceDevice,
			Status:       "FAILED",
			TotalBytes:   totalBytes,
			Error:        err.Error(),
		})
		status := http.StatusInternalServerError
		if errors.Is(err, files.ErrInvalidFileName) {
			status = http.StatusBadRequest
		} else if errors.Is(err, files.ErrFileTooLarge) {
			status = http.StatusRequestEntityTooLarge
		} else if errors.Is(err, files.ErrQuotaExceeded) {
			status = http.StatusInsufficientStorage
		}
		writeJSON(w, status, map[string]any{"ok": false, "error": err.Error()})
		return
	}

	s.logf("FILE_UPLOAD completed: id=%s name=%q size=%d path=%q from=%q", entry.FileID, entry.FileName, entry.SizeBytes, entry.SavedPath, sourceDevice)
	s.broadcastFileProgress(protocol.FileTransferProgressPayload{
		FileID:        entry.FileID,
		FileName:      entry.FileName,
		SourceDevice:  entry.SourceDevice,
		Status:        "COMPLETED",
		ReceivedBytes: entry.SizeBytes,
		TotalBytes:    entry.SizeBytes,
		SavedPath:     entry.SavedPath,
	})
	s.broadcastFileReceived(entry)
	s.notify("收到文件", fmt.Sprintf("来自 %s：%s", sourceDevice, entry.FileName))
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":   true,
		"file": entry,
	})
}

func (s *Server) handleAdminFilesReveal(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	if s.cfg.Files == nil {
		writeJSON(w, http.StatusServiceUnavailable, map[string]any{"ok": false, "error": "file transfer store unavailable"})
		return
	}
	var req struct {
		FileID string `json:"fileId"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 4096)).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "invalid JSON body"})
		return
	}
	fileID := strings.TrimSpace(req.FileID)
	if fileID == "" {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "missing fileId"})
		return
	}
	_, absPath, ok := s.cfg.Files.Get(fileID)
	if !ok {
		writeJSON(w, http.StatusNotFound, map[string]any{"ok": false, "error": "file not found"})
		return
	}
	if s.cfg.RevealFileFunc != nil {
		if err := s.cfg.RevealFileFunc(absPath); err != nil {
			s.logf("FILE_REVEAL failed: id=%s err=%v", fileID, err)
			writeJSON(w, http.StatusInternalServerError, map[string]any{"ok": false, "error": "failed to reveal file"})
			return
		}
	}
	s.logf("FILE_REVEAL ok: id=%s path=%q", fileID, absPath)
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":   true,
		"path": absPath,
	})
}

func (s *Server) handleFiles(w http.ResponseWriter, r *http.Request) {
	if s.cfg.Files == nil {
		writeJSON(w, http.StatusServiceUnavailable, map[string]any{"ok": false, "error": "file transfer store unavailable"})
		return
	}
	if _, ok := s.authenticateRequestOrLocalAdmin(r); !ok {
		writeJSON(w, http.StatusUnauthorized, map[string]any{"ok": false, "error": "missing or invalid X-Cast-Token"})
		return
	}

	switch r.Method {
	case http.MethodGet:
		writeJSON(w, http.StatusOK, map[string]any{
			"ok":    true,
			"files": s.cfg.Files.List(),
		})
	case http.MethodDelete:
		id := strings.TrimSpace(r.URL.Query().Get("id"))
		if id == "" {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "missing id query parameter"})
			return
		}
		if err := s.cfg.Files.Delete(id); err != nil {
			if errors.Is(err, files.ErrFileNotFound) {
				writeJSON(w, http.StatusNotFound, map[string]any{"ok": false, "error": err.Error()})
				return
			}
			writeJSON(w, http.StatusInternalServerError, map[string]any{"ok": false, "error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"ok": true})
	default:
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
	}
}

func (s *Server) handleFileDownload(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	// Security: NEVER accept ?token= in query string; require X-Cast-Token header or valid local admin cookie.
	if _, ok := s.authenticateRequestOrLocalAdmin(r); !ok {
		writeJSON(w, http.StatusUnauthorized, map[string]any{"ok": false, "error": "missing or invalid authentication header/cookie"})
		return
	}
	if s.cfg.Files == nil {
		writeJSON(w, http.StatusServiceUnavailable, map[string]any{"ok": false, "error": "file transfer store unavailable"})
		return
	}

	id := strings.TrimSpace(r.URL.Query().Get("id"))
	if id == "" {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "missing id query parameter"})
		return
	}
	entry, diskPath, ok := s.cfg.Files.Get(id)
	if !ok {
		writeJSON(w, http.StatusNotFound, map[string]any{"ok": false, "error": "file not found"})
		return
	}

	f, err := os.Open(diskPath)
	if err != nil {
		writeJSON(w, http.StatusNotFound, map[string]any{"ok": false, "error": "file unavailable"})
		return
	}
	defer f.Close()

	stat, err := f.Stat()
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]any{"ok": false, "error": "unable to stat file"})
		return
	}

	disp := fmt.Sprintf("attachment; filename=%q; filename*=UTF-8''%s", entry.FileName, url.PathEscape(entry.FileName))
	w.Header().Set("Content-Disposition", disp)
	http.ServeContent(w, r, entry.FileName, stat.ModTime(), f)
}

func (s *Server) handleControlToggle(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}

	var req struct {
		Enabled *bool `json:"enabled"`
	}
	raw, _ := io.ReadAll(io.LimitReader(r.Body, 4096))
	if len(strings.TrimSpace(string(raw))) > 0 {
		if err := json.Unmarshal(raw, &req); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "invalid JSON body"})
			return
		}
	}

	next := !s.cfg.Input.Enabled()
	if req.Enabled != nil {
		next = *req.Enabled
	}
	s.cfg.Input.SetEnabled(next)
	if !next {
		// Least-privilege: when remote control is disabled, strip REMOTE_CONTROL from active sessions
		// without untrusting or deleting any TrustedDevice.
		s.cfg.Pairing.RevokePermissionAll(protocol.CapRemoteControl)
	}
	s.logf("CONTROL_TOGGLE: enabled=%v", next)
	s.broadcastStatusUpdate()

	writeJSON(w, http.StatusOK, map[string]any{
		"ok":             true,
		"controlEnabled": next,
	})
}

func (s *Server) handlePinRefresh(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "method not allowed"})
		return
	}
	pin, exp := s.cfg.Pairing.RefreshPIN()
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":             true,
		"pin":            pin,
		"pinExpiresAtMs": exp.UnixMilli(),
	})
}

// ---- WebSocket Hub ----

func (s *Server) tryAcquireWSSlot(remoteIP string) bool {
	s.hubMu.Lock()
	defer s.hubMu.Unlock()
	if s.wsTotal >= s.maxWSConns {
		return false
	}
	if s.wsPerIP[remoteIP] >= s.maxWSPerIP {
		return false
	}
	s.wsTotal++
	s.wsPerIP[remoteIP]++
	return true
}

func (s *Server) releaseWSSlot(remoteIP string) {
	s.hubMu.Lock()
	if s.wsTotal > 0 {
		s.wsTotal--
	}
	if n := s.wsPerIP[remoteIP]; n <= 1 {
		delete(s.wsPerIP, remoteIP)
	} else {
		s.wsPerIP[remoteIP] = n - 1
	}
	s.hubMu.Unlock()
}

func (s *Server) handleWS(w http.ResponseWriter, r *http.Request) {
	remoteIP := extractRemoteIP(r.RemoteAddr)
	if !s.tryAcquireWSSlot(remoteIP) {
		writeJSON(w, http.StatusServiceUnavailable, map[string]any{
			"ok":    false,
			"error": "too many websocket connections",
		})
		return
	}

	conn, err := ws.UpgradeWithOptions(w, r, &ws.UpgradeOptions{
		CheckOrigin: s.checkWSOrigin,
	})
	if err != nil {
		s.releaseWSSlot(remoteIP)
		s.cfg.Logf("ws upgrade error from %s: %v", r.RemoteAddr, err)
		return
	}

	// Enforce strict 64 KiB payload cap before authentication (raised to 16 MiB ONLY for authenticated PUBLISHER).
	conn.SetMaxPayloadBytes(PreAuthMaxPayloadBytes)

	clientID := "ws-" + strconv.FormatUint(s.clientSeq.Add(1), 10)
	client := newWSClient(clientID, conn, remoteIP, isLoopbackRemoteAddr(r.RemoteAddr))
	s.logf("WS connected: id=%s ip=%s loopback=%v", clientID, remoteIP, client.isLoopback)

	// Refresh read deadline whenever a Pong arrives on an authenticated connection.
	conn.OnPong = func() {
		if client.isAuthenticated() {
			_ = conn.SetReadDeadline(time.Now().Add(s.wsReadTimeout))
		}
	}

	// Accept X-Cast-Token during WS handshake to authenticate immediately.
	if hdrToken := strings.TrimSpace(r.Header.Get("X-Cast-Token")); hdrToken != "" {
		if sess, ok := s.cfg.Pairing.VerifyToken(hdrToken); ok {
			client.mu.Lock()
			client.authenticated = true
			client.isLocalAdmin = sess.IsLocal
			client.sessionToken = hdrToken
			client.deviceID = sess.ClientID
			client.clientName = sess.ClientName
			client.mu.Unlock()
			s.logf("WS auth ok (header): id=%s client=%q (%s) ip=%s", clientID, sess.ClientName, sess.ClientID, remoteIP)
		} else {
			s.logf("WS auth fail (header): id=%s ip=%s", clientID, remoteIP)
		}
	}

	s.hubMu.Lock()
	s.clients[client] = struct{}{}
	s.hubMu.Unlock()

	go client.writeLoop()
	go s.controlWorker(client)
	defer s.removeClient(client)

	// Send initial STATUS_UPDATE upon connect.
	s.sendStatusUpdate(client)

	// Mandatory Authentication Gate: require valid X-Cast-Token or AUTH within wsAuthTimeout (default 3s).
	if !client.isAuthenticated() {
		authDeadline := time.Now().Add(s.wsAuthTimeout)
		for !client.isAuthenticated() {
			_ = conn.SetReadDeadline(authDeadline)
			opcode, data, err := conn.ReadMessage()
			if err != nil {
				var netErr net.Error
				if errors.As(err, &netErr) && netErr.Timeout() {
					s.sendEnvelope(client, protocol.MsgAuthFail, "", map[string]any{
						"error": "authentication timeout",
					})
					client.closeWithCode(ws.ClosePolicyViolation, "authentication timeout")
				}
				return
			}
			if opcode == ws.OpBinary {
				s.sendError(client, "", "UNAUTHORIZED", "authentication required before binary frames")
				client.closeWithCode(ws.ClosePolicyViolation, "authentication required")
				return
			}
			if opcode != ws.OpText {
				continue
			}
			var env protocol.WsEnvelope
			if err := json.Unmarshal(data, &env); err != nil {
				s.sendError(client, "", "BAD_JSON", "invalid JSON envelope")
				client.closeWithCode(ws.ClosePolicyViolation, "invalid JSON")
				return
			}
			switch env.Type {
			case protocol.MsgHello:
				s.handleWSHello(client, env)
			case protocol.MsgAuth:
				if !s.handleWSAuth(client, env) {
					client.closeWithCode(ws.ClosePolicyViolation, "invalid session token")
					return
				}
			default:
				s.sendError(client, env.RequestID, "UNAUTHORIZED", "authentication required before "+env.Type)
				client.closeWithCode(ws.ClosePolicyViolation, "authentication required")
				return
			}
		}
	}

	// Start periodic heartbeat Ping loop for authenticated connection.
	go s.pingLoop(client)

	// Authenticated message loop with idle read timeout refreshed on every frame & Pong.
	for {
		_ = conn.SetReadDeadline(time.Now().Add(s.wsReadTimeout))
		opcode, data, err := conn.ReadMessage()
		if err != nil {
			return
		}
		// Re-verify token is still valid (not expired or revoked).
		_, tok, _ := client.authInfo()
		if _, ok := s.cfg.Pairing.VerifyToken(tok); !ok {
			s.sendEnvelope(client, protocol.MsgAuthFail, "", map[string]any{
				"error": "session expired or revoked",
			})
			client.closeWithCode(ws.ClosePolicyViolation, "session revoked")
			return
		}
		switch opcode {
		case ws.OpText:
			s.handleWSText(client, data)
		case ws.OpBinary:
			s.handleWSBinary(client, data)
		}
	}
}

func (s *Server) pingLoop(client *wsClient) {
	ticker := time.NewTicker(s.wsPingInterval)
	defer ticker.Stop()
	for {
		select {
		case <-client.done:
			return
		case <-ticker.C:
			client.enqueuePing([]byte("qc-hb"))
		}
	}
}

func (s *Server) controlWorker(client *wsClient) {
	for {
		select {
		case <-client.done:
			return
		case task := <-client.ctrlCh:
			if err := s.cfg.Input.ExecuteForClient(client.id, task.payload); err != nil {
				code := "CONTROL_ERROR"
				if errors.Is(err, input.ErrControlDisabled) {
					code = "CONTROL_DISABLED"
				}
				s.sendError(client, task.requestID, code, err.Error())
			}
		}
	}
}

func (s *Server) removeClient(client *wsClient) {
	client.close()
	wasPublisher := false
	client.mu.RLock()
	cName := client.clientName
	cRole := client.role
	client.mu.RUnlock()
	s.logf("WS disconnected: id=%s role=%s client=%q ip=%s", client.id, cRole, cName, client.remoteIP)

	endedName := cName
	if client.slotReleased.CompareAndSwap(false, true) {
		s.hubMu.Lock()
		delete(s.clients, client)
		if s.wsTotal > 0 {
			s.wsTotal--
		}
		if n := s.wsPerIP[client.remoteIP]; n <= 1 {
			delete(s.wsPerIP, client.remoteIP)
		} else {
			s.wsPerIP[client.remoteIP] = n - 1
		}
		if s.publisher == client {
			if s.streamInfo != nil && strings.TrimSpace(s.streamInfo.SourceDeviceName) != "" {
				endedName = strings.TrimSpace(s.streamInfo.SourceDeviceName)
			}
			s.publisher = nil
			s.streamInfo = nil
			wasPublisher = true
		}
		s.hubMu.Unlock()
	} else {
		s.hubMu.Lock()
		delete(s.clients, client)
		if s.publisher == client {
			if s.streamInfo != nil && strings.TrimSpace(s.streamInfo.SourceDeviceName) != "" {
				endedName = strings.TrimSpace(s.streamInfo.SourceDeviceName)
			}
			s.publisher = nil
			s.streamInfo = nil
			wasPublisher = true
		}
		s.hubMu.Unlock()
	}

	if wasPublisher {
		s.setLatestConfigFrame(nil)
	}

	// Clean up per-viewer ABR metrics window and release any stuck mouse buttons held by this client.
	s.removeViewerMetrics(client)
	if s.cfg.Input != nil {
		_ = s.cfg.Input.ReleaseClientButtons(client.id)
	}

	if wasPublisher {
		s.broadcastStatusUpdateWithEnd(endedName)
	}
}

func (s *Server) sendEnvelope(client *wsClient, msgType, requestID string, payload any) {
	var raw json.RawMessage
	if payload != nil {
		if b, err := json.Marshal(payload); err == nil {
			raw = b
		}
	}
	encoded, err := json.Marshal(protocol.WsEnvelope{
		Type:      msgType,
		RequestID: requestID,
		Payload:   raw,
	})
	if err != nil {
		return
	}
	client.enqueueText(encoded)
}

func (s *Server) sendError(client *wsClient, requestID, code, message string) {
	s.sendEnvelope(client, protocol.MsgError, requestID, map[string]any{
		"code":    code,
		"message": message,
	})
}

func (s *Server) statusPayload() map[string]any {
	streaming, publishers, viewers, info := s.hubCounts()
	controlEnabled := s.cfg.Input.Enabled()
	return map[string]any{
		"deviceId":       s.cfg.DeviceID,
		"deviceName":     s.getDeviceName(),
		"deviceType":     protocol.DeviceTypePC,
		"streaming":      streaming,
		"controlEnabled": controlEnabled,
		"publisherCount": publishers,
		"viewerCount":    viewers,
		"capabilities":   s.capabilities(controlEnabled),
		"streamInfo":     info,
	}
}

func (s *Server) sendStatusUpdate(client *wsClient) {
	s.sendEnvelope(client, protocol.MsgStatusUpdate, "", s.statusPayload())
}

func (s *Server) authenticatedTargets(exclude *wsClient) []*wsClient {
	s.hubMu.RLock()
	candidates := make([]*wsClient, 0, len(s.clients))
	for c := range s.clients {
		if c == exclude {
			continue
		}
		if c.isAuthenticated() {
			candidates = append(candidates, c)
		}
	}
	s.hubMu.RUnlock()

	targets := make([]*wsClient, 0, len(candidates))
	for _, c := range candidates {
		authed, tok, _ := c.authInfo()
		if !authed || tok == "" {
			continue
		}
		if _, ok := s.cfg.Pairing.VerifyToken(tok); ok {
			targets = append(targets, c)
		}
	}
	return targets
}

func (s *Server) broadcastStatusUpdate() {
	payload := s.statusPayload()
	for _, c := range s.authenticatedTargets(nil) {
		s.sendEnvelope(c, protocol.MsgStatusUpdate, "", payload)
	}
}

func (s *Server) broadcastStatusUpdateWithEnd(endedDeviceName string) {
	payload := s.statusPayload()
	payload["streamEnded"] = true
	if name := strings.TrimSpace(endedDeviceName); name != "" {
		payload["endedDeviceName"] = name
		payload["message"] = name + " 已结束投屏"
	} else {
		payload["message"] = "对方已结束投屏"
	}
	for _, c := range s.authenticatedTargets(nil) {
		s.sendEnvelope(c, protocol.MsgStatusUpdate, "", payload)
	}
}

func (s *Server) broadcastClipboard(p protocol.HandoffClipboardPayload, exclude *wsClient) {
	for _, c := range s.authenticatedTargets(exclude) {
		s.sendEnvelope(c, protocol.MsgHandoffClipboard, "", p)
	}
}

func (s *Server) broadcastFileReceived(entry protocol.FileTransferEntry) {
	for _, c := range s.authenticatedTargets(nil) {
		s.sendEnvelope(c, protocol.MsgHandoffFileReceived, "", entry)
	}
}

func (s *Server) broadcastFileProgress(p protocol.FileTransferProgressPayload) {
	for _, c := range s.authenticatedTargets(nil) {
		s.sendEnvelope(c, protocol.MsgFileTransferProgress, "", p)
	}
}

func (s *Server) broadcastPairPending(p pairing.PendingPair) {
	for _, c := range s.authenticatedTargets(nil) {
		_, _, isLocalAdmin := c.authInfo()
		if c.isLoopback && isLocalAdmin {
			s.sendEnvelope(c, protocol.MsgPairPending, "", p)
		}
	}
}

func (s *Server) requestKeyframeRateLimited(pub *wsClient, reason string) {
	if pub == nil {
		return
	}
	now := s.now()
	s.keyframeReqMu.Lock()
	if !s.lastKeyframeReqAt.IsZero() && now.Sub(s.lastKeyframeReqAt) < time.Second {
		s.keyframeReqMu.Unlock()
		return
	}
	s.lastKeyframeReqAt = now
	s.keyframeReqMu.Unlock()

	s.sendEnvelope(pub, protocol.MsgRequestKeyframe, "", map[string]any{
		"reason": reason,
	})
}

// ---- Per-Viewer Windowed Worst-Case ABR ----

func (s *Server) clearViewerMetrics() {
	s.metricsMu.Lock()
	s.viewerMetrics = make(map[*wsClient]*viewerMetricWindow)
	s.metricsMu.Unlock()
}

func (s *Server) removeViewerMetrics(c *wsClient) {
	s.metricsMu.Lock()
	delete(s.viewerMetrics, c)
	s.metricsMu.Unlock()
}

func (s *Server) recordViewerMetrics(c *wsClient, m protocol.StreamMetricsPayload) {
	now := s.now()
	s.metricsMu.Lock()
	w := s.viewerMetrics[c]
	if w == nil {
		w = &viewerMetricWindow{}
		s.viewerMetrics[c] = w
	}
	w.hasSample = true
	w.sampleAt = now
	w.lastSample = m
	s.metricsMu.Unlock()
}

func (s *Server) recordServerDrops(c *wsClient, count int) {
	if count <= 0 {
		return
	}
	now := s.now()
	s.metricsMu.Lock()
	w := s.viewerMetrics[c]
	if w == nil {
		w = &viewerMetricWindow{}
		s.viewerMetrics[c] = w
	}
	w.serverDrops = append(w.serverDrops, serverDropEvent{at: now, count: count})
	s.metricsMu.Unlock()
}

func (s *Server) aggregateWorstCaseMetrics(activeViewers []*wsClient) (protocol.StreamMetricsPayload, bool) {
	now := s.now()
	cutoff := now.Add(-s.abrWindow)

	activeSet := make(map[*wsClient]struct{}, len(activeViewers))
	for _, v := range activeViewers {
		activeSet[v] = struct{}{}
	}

	s.metricsMu.Lock()
	defer s.metricsMu.Unlock()

	var agg protocol.StreamMetricsPayload
	haveAny := false
	haveFPS := false

	for v, w := range s.viewerMetrics {
		if _, alive := activeSet[v]; !alive {
			delete(s.viewerMetrics, v)
			continue
		}

		// Prune expired server-side drop events outside the 6s sliding window.
		keepDrops := w.serverDrops[:0]
		serverDropSum := 0
		for _, ev := range w.serverDrops {
			if !ev.at.Before(cutoff) {
				keepDrops = append(keepDrops, ev)
				serverDropSum += ev.count
			}
		}
		w.serverDrops = keepDrops

		sampleValid := w.hasSample && !w.sampleAt.Before(cutoff)
		if !sampleValid && serverDropSum == 0 {
			continue
		}

		haveAny = true
		vDropped := serverDropSum
		vQueue := v.videoQueueLen()
		vRTT := 0
		var vFPS float64

		if sampleValid {
			vDropped += w.lastSample.DroppedFrames
			if w.lastSample.QueueDepth > vQueue {
				vQueue = w.lastSample.QueueDepth
			}
			vRTT = w.lastSample.RTTMs
			vFPS = w.lastSample.FPS
		}

		if vDropped > agg.DroppedFrames {
			agg.DroppedFrames = vDropped
		}
		if vQueue > agg.QueueDepth {
			agg.QueueDepth = vQueue
		}
		if vRTT > agg.RTTMs {
			agg.RTTMs = vRTT
		}
		if vFPS > 0 {
			if !haveFPS || vFPS < agg.FPS {
				agg.FPS = vFPS
				haveFPS = true
			}
		}
	}

	return agg, haveAny
}

func (s *Server) evaluateWorstCaseABR(pub *wsClient, viewers []*wsClient) {
	if s.cfg.ABR == nil {
		return
	}
	maxBitrate := protocol.ABRMaxBitrateKbps
	s.cfg.ABR.SetMaxBitrateKbps(maxBitrate)
	agg, ok := s.aggregateWorstCaseMetrics(viewers)
	if !ok {
		return
	}
	if adj, changed := s.cfg.ABR.Evaluate(agg); changed {
		if adj.TargetBitrateKbps > maxBitrate {
			adj.TargetBitrateKbps = maxBitrate
		}
		if pub != nil {
			s.sendEnvelope(pub, protocol.MsgStreamAdjust, "", adj)
		}
		for _, v := range viewers {
			if v != pub {
				s.sendEnvelope(v, protocol.MsgStreamAdjust, "", adj)
			}
		}
	}
}

func (s *Server) handleWSHello(client *wsClient, env protocol.WsEnvelope) {
	var hello struct {
		DeviceName string `json:"deviceName"`
	}
	if len(env.Payload) > 0 {
		_ = json.Unmarshal(env.Payload, &hello)
		if hello.DeviceName != "" {
			client.mu.Lock()
			client.clientName = hello.DeviceName
			client.mu.Unlock()
		}
	}
	s.sendEnvelope(client, protocol.MsgHello, env.RequestID, map[string]any{
		"deviceId":        s.cfg.DeviceID,
		"deviceName":      s.getDeviceName(),
		"deviceType":      protocol.DeviceTypePC,
		"protocolVersion": protocol.ProtocolVersion,
		"capabilities":    s.capabilities(s.cfg.Input.Enabled()),
	})
	s.sendStatusUpdate(client)
}

func (s *Server) handleWSAuth(client *wsClient, env protocol.WsEnvelope) bool {
	tok := strings.TrimSpace(env.Token)
	if tok == "" && len(env.Payload) > 0 {
		var p struct {
			Token string `json:"token"`
		}
		if json.Unmarshal(env.Payload, &p) == nil {
			tok = strings.TrimSpace(p.Token)
		}
	}
	sess, ok := s.cfg.Pairing.VerifyToken(tok)
	if !ok {
		s.logf("WS auth fail: id=%s ip=%s", client.id, client.remoteIP)
		s.sendEnvelope(client, protocol.MsgAuthFail, env.RequestID, map[string]any{
			"error": "invalid or expired session token",
		})
		return false
	}
	client.mu.Lock()
	client.authenticated = true
	client.isLocalAdmin = sess.IsLocal
	client.sessionToken = tok
	client.deviceID = sess.ClientID
	client.clientName = sess.ClientName
	client.mu.Unlock()
	s.logf("WS auth ok: id=%s client=%q (%s) ip=%s", client.id, sess.ClientName, sess.ClientID, client.remoteIP)
	s.sendEnvelope(client, protocol.MsgAuthOK, env.RequestID, map[string]any{
		"clientId":    sess.ClientID,
		"clientName":  sess.ClientName,
		"permissions": sess.Permissions,
	})
	return true
}

func (s *Server) verifyWSAuth(client *wsClient, envToken string) (pairing.Session, bool) {
	tok := strings.TrimSpace(envToken)
	if tok == "" {
		client.mu.RLock()
		tok = client.sessionToken
		client.mu.RUnlock()
	}
	sess, ok := s.cfg.Pairing.VerifyToken(tok)
	if ok {
		client.mu.Lock()
		client.authenticated = true
		client.isLocalAdmin = sess.IsLocal
		client.sessionToken = tok
		client.deviceID = sess.ClientID
		client.clientName = sess.ClientName
		client.mu.Unlock()
	}
	return sess, ok
}

func (s *Server) handleWSText(client *wsClient, data []byte) {
	var env protocol.WsEnvelope
	if err := json.Unmarshal(data, &env); err != nil {
		s.sendError(client, "", "BAD_JSON", "invalid JSON envelope")
		return
	}

	switch env.Type {
	case protocol.MsgHello:
		s.handleWSHello(client, env)

	case protocol.MsgAuth:
		s.handleWSAuth(client, env)

	case protocol.MsgPing:
		var pongPayload any = map[string]any{}
		if len(env.Payload) > 0 {
			pongPayload = env.Payload
		}
		s.sendEnvelope(client, protocol.MsgPong, env.RequestID, pongPayload)

	case protocol.MsgStatusUpdate:
		client.mu.RLock()
		isPub := client.authenticated && client.role == protocol.RolePublisher
		fallbackName := client.clientName
		client.mu.RUnlock()
		if !isPub {
			return
		}
		var upd struct {
			SourceDeviceName    string                       `json:"sourceDeviceName,omitempty"`
			Width               int                          `json:"width,omitempty"`
			Height              int                          `json:"height,omitempty"`
			FPS                 int                          `json:"fps,omitempty"`
			BitrateKbps         int                          `json:"bitrateKbps,omitempty"`
			Codec               string                       `json:"codec,omitempty"`
			EncoderName         string                       `json:"encoderName,omitempty"`
			ControlEnabled      *bool                        `json:"controlEnabled,omitempty"`
			AccessibilityActive *bool                        `json:"accessibilityActive,omitempty"`
			StreamInfo          *protocol.StreamStartPayload `json:"streamInfo,omitempty"`
		}
		if len(env.Payload) > 0 && json.Unmarshal(env.Payload, &upd) == nil {
			s.hubMu.Lock()
			if s.publisher == client {
				if s.streamInfo == nil {
					s.streamInfo = &protocol.StreamStartPayload{Role: protocol.RolePublisher, SourceDeviceName: fallbackName}
				}
				if upd.StreamInfo != nil {
					si := upd.StreamInfo
					if si.SourceDeviceName != "" {
						s.streamInfo.SourceDeviceName = si.SourceDeviceName
					}
					if si.Width > 0 {
						s.streamInfo.Width = si.Width
					}
					if si.Height > 0 {
						s.streamInfo.Height = si.Height
					}
					if si.FPS > 0 {
						s.streamInfo.FPS = si.FPS
					}
					if si.BitrateKbps > 0 {
						s.streamInfo.BitrateKbps = si.BitrateKbps
					}
					if si.Codec != "" {
						s.streamInfo.Codec = si.Codec
					}
					if si.EncoderName != "" {
						s.streamInfo.EncoderName = si.EncoderName
					}
					if si.ControlEnabled != nil {
						s.streamInfo.ControlEnabled = si.ControlEnabled
					}
					if si.AccessibilityActive != nil {
						s.streamInfo.AccessibilityActive = si.AccessibilityActive
					}
				}
				if upd.SourceDeviceName != "" {
					s.streamInfo.SourceDeviceName = upd.SourceDeviceName
				}
				if upd.Width > 0 {
					s.streamInfo.Width = upd.Width
				}
				if upd.Height > 0 {
					s.streamInfo.Height = upd.Height
				}
				if upd.FPS > 0 {
					s.streamInfo.FPS = upd.FPS
				}
				if upd.BitrateKbps > 0 {
					s.streamInfo.BitrateKbps = upd.BitrateKbps
				}
				if upd.Codec != "" {
					s.streamInfo.Codec = upd.Codec
				}
				if upd.EncoderName != "" {
					s.streamInfo.EncoderName = upd.EncoderName
				}
				if upd.ControlEnabled != nil {
					s.streamInfo.ControlEnabled = upd.ControlEnabled
				}
				if upd.AccessibilityActive != nil {
					s.streamInfo.AccessibilityActive = upd.AccessibilityActive
				}
			}
			s.hubMu.Unlock()
			s.broadcastStatusUpdate()
		}

	case protocol.MsgAppsList:
		if _, ok := s.verifyWSAuth(client, env.Token); !ok {
			s.sendError(client, env.RequestID, "UNAUTHORIZED", "valid session token required for APPS_LIST")
			return
		}
		s.sendEnvelope(client, protocol.MsgAppsList, env.RequestID, map[string]any{
			"apps": s.cfg.Handoff.Apps(),
		})

	case protocol.MsgStreamStart:
		sess, ok := s.verifyWSAuth(client, env.Token)
		if !ok {
			s.sendError(client, env.RequestID, "UNAUTHORIZED", "valid session token required for STREAM_START")
			return
		}
		var p protocol.StreamStartPayload
		if len(env.Payload) > 0 {
			if err := json.Unmarshal(env.Payload, &p); err != nil {
				s.sendError(client, env.RequestID, "BAD_PAYLOAD", "invalid STREAM_START payload")
				return
			}
		}
		role := strings.ToUpper(strings.TrimSpace(p.Role))
		if role != protocol.RolePublisher && role != protocol.RoleViewer {
			role = protocol.RoleViewer
		}

		if role == protocol.RolePublisher {
			if !s.cfg.Pairing.HasPermission(sess.Token, protocol.CapCastSend) &&
				!s.cfg.Pairing.HasPermission(sess.Token, protocol.CapCastReceive) {
				s.sendError(client, env.RequestID, "FORBIDDEN", "session lacks permission to publish stream")
				return
			}
			_, _, isLocalAdmin := client.authInfo()
			var displaced *wsClient

			s.hubMu.Lock()
			if s.publisher != nil && s.publisher != client {
				if !(client.isLoopback && isLocalAdmin) {
					s.hubMu.Unlock()
					s.sendError(client, env.RequestID, "PUBLISHER_OCCUPIED", "publisher slot already occupied")
					return
				}
				displaced = s.publisher
			}
			client.mu.RLock()
			cName := client.clientName
			client.mu.RUnlock()
			cp := p
			if strings.TrimSpace(cp.SourceDeviceName) == "" {
				if strings.TrimSpace(cName) != "" {
					cp.SourceDeviceName = cName
				} else if strings.TrimSpace(sess.ClientName) != "" {
					cp.SourceDeviceName = sess.ClientName
				} else {
					cp.SourceDeviceName = client.remoteIP
				}
			}
			s.publisher = client
			s.streamInfo = &cp
			s.hubMu.Unlock()

			s.setLatestConfigFrame(nil)
			s.clearViewerMetrics()

			if displaced != nil {
				displaced.mu.Lock()
				displaced.role = ""
				displaced.mu.Unlock()
				displaced.conn.SetMaxPayloadBytes(PreAuthMaxPayloadBytes)
				s.sendEnvelope(displaced, protocol.MsgStreamStop, "", map[string]any{
					"reason": "replaced_by_local_admin",
				})
			}

			client.mu.Lock()
			client.role = protocol.RolePublisher
			client.mu.Unlock()
			// Raise WS payload limit to 16 MiB ONLY for authenticated PUBLISHER connections.
			client.conn.SetMaxPayloadBytes(PublisherMaxPayloadBytes)

			if s.cfg.ABR != nil {
				s.cfg.ABR.SetMaxBitrateKbps(protocol.ABRMaxBitrateKbps)
				s.cfg.ABR.Reset(p.BitrateKbps)
			}
			s.logf("PUBLISHER started: %s %dx%d@%dfps %s %dkbps", cp.SourceDeviceName, cp.Width, cp.Height, cp.FPS, cp.Codec, cp.BitrateKbps)
			s.broadcastStatusUpdate()
			s.notify("星链投屏", fmt.Sprintf("%s 正在投屏到本机，点击打开控制台", cp.SourceDeviceName))
		} else {
			client.mu.Lock()
			client.role = protocol.RoleViewer
			viewerName := client.clientName
			client.mu.Unlock()
			client.conn.SetMaxPayloadBytes(PreAuthMaxPayloadBytes)
			s.logf("STREAM_START VIEWER: id=%s client=%q ip=%s", client.id, viewerName, client.remoteIP)

			// VIEWER joined: replay cached SPS/PPS config + latest IDR keyframe immediately for instant static-screen display.
			cfgFrame := s.getLatestConfigFrame()
			kfFrame := s.getLatestKeyframe()
			s.hubMu.RLock()
			pub := s.publisher
			s.hubMu.RUnlock()

			if len(cfgFrame) > 0 {
				cp := make([]byte, len(cfgFrame))
				copy(cp, cfgFrame)
				client.enqueueVideo(cp, true, false)
			}
			if len(kfFrame) > 0 {
				cp := make([]byte, len(kfFrame))
				copy(cp, kfFrame)
				client.enqueueVideo(cp, false, true)
			}
			if pub != nil && pub != client {
				s.sendEnvelope(pub, protocol.MsgRequestKeyframe, "", map[string]any{
					"reason": "viewer_joined",
				})
			}
			s.sendStatusUpdate(client)
		}

	case protocol.MsgStreamStop:
		client.mu.Lock()
		prevRole := client.role
		cName := client.clientName
		client.role = ""
		client.mu.Unlock()
		client.conn.SetMaxPayloadBytes(PreAuthMaxPayloadBytes)
		s.logf("STREAM_STOP: id=%s role=%s client=%q", client.id, prevRole, cName)

		wasPub := false
		endedName := cName
		if prevRole == protocol.RolePublisher {
			s.hubMu.Lock()
			if s.publisher == client {
				if s.streamInfo != nil && strings.TrimSpace(s.streamInfo.SourceDeviceName) != "" {
					endedName = strings.TrimSpace(s.streamInfo.SourceDeviceName)
				}
				s.publisher = nil
				s.streamInfo = nil
				wasPub = true
			}
			s.hubMu.Unlock()
		}
		if wasPub {
			s.setLatestConfigFrame(nil)
			s.broadcastStatusUpdateWithEnd(endedName)
		}

	case protocol.MsgRequestKeyframe:
		s.hubMu.RLock()
		pub := s.publisher
		s.hubMu.RUnlock()
		if pub != nil && pub != client {
			s.sendEnvelope(pub, protocol.MsgRequestKeyframe, env.RequestID, map[string]any{
				"reason": "viewer_request",
			})
		}

	case protocol.MsgStreamMetrics:
		var m protocol.StreamMetricsPayload
		if len(env.Payload) > 0 {
			if err := json.Unmarshal(env.Payload, &m); err != nil {
				s.sendError(client, env.RequestID, "BAD_PAYLOAD", "invalid STREAM_METRICS payload")
				return
			}
		}

		s.recordViewerMetrics(client, m)

		s.hubMu.RLock()
		pub := s.publisher
		viewers := make([]*wsClient, 0, len(s.clients))
		for c := range s.clients {
			c.mu.RLock()
			isViewer := c.authenticated && c.role == protocol.RoleViewer
			c.mu.RUnlock()
			if isViewer {
				viewers = append(viewers, c)
			}
		}
		s.hubMu.RUnlock()

		if pub != nil && pub != client {
			s.sendEnvelope(pub, protocol.MsgStreamMetrics, "", m)
		}

		// Ensure the reporting client is included even if it hasn't explicitly sent STREAM_START(VIEWER).
		foundSelf := false
		for _, v := range viewers {
			if v == client {
				foundSelf = true
				break
			}
		}
		if !foundSelf && client != pub {
			viewers = append(viewers, client)
		}

		s.evaluateWorstCaseABR(pub, viewers)

	case protocol.MsgControlInput:
		sess, ok := s.verifyWSAuth(client, env.Token)
		if !ok {
			s.sendError(client, env.RequestID, "UNAUTHORIZED", "valid session token required for CONTROL_INPUT")
			return
		}
		if !s.cfg.Pairing.HasPermission(sess.Token, protocol.CapRemoteControl) {
			s.sendError(client, env.RequestID, "FORBIDDEN", "session lacks REMOTE_CONTROL permission")
			return
		}
		var p protocol.ControlInputPayload
		if err := json.Unmarshal(env.Payload, &p); err != nil {
			s.sendError(client, env.RequestID, "BAD_PAYLOAD", "invalid CONTROL_INPUT payload")
			return
		}
		if strings.EqualFold(strings.TrimSpace(p.Action), protocol.ActionTextInput) && len(p.Text) > MaxControlTextBytes {
			s.sendError(client, env.RequestID, "TEXT_TOO_LONG", fmt.Sprintf("TEXT_INPUT exceeds maximum %d bytes", MaxControlTextBytes))
			return
		}
		if !strings.EqualFold(strings.TrimSpace(p.Action), protocol.ActionPointerMove) {
			s.logf("CONTROL_INPUT: from=%q action=%s", sess.ClientName, p.Action)
		}

		// If a remote publisher (non-loopback device such as Quest/Phone) is streaming to this hub,
		// relay control input to the remote publisher; otherwise dispatch to per-client control worker.
		s.hubMu.RLock()
		pub := s.publisher
		s.hubMu.RUnlock()

		if pub != nil && pub != client && !pub.isLoopback {
			s.sendEnvelope(pub, protocol.MsgControlInput, env.RequestID, p)
			return
		}

		select {
		case <-client.done:
		case client.ctrlCh <- controlTask{requestID: env.RequestID, payload: p}:
		default:
			s.sendError(client, env.RequestID, "CONTROL_OVERLOADED", "control input queue full")
		}

	case protocol.MsgHandoffOpenURL, protocol.MsgHandoffClipboard, protocol.MsgHandoffLaunchApp:
		sess, ok := s.verifyWSAuth(client, env.Token)
		if !ok {
			s.sendError(client, env.RequestID, "UNAUTHORIZED", "valid session token required for handoff")
			return
		}
		ev, err := s.dispatchHandoff(httpHandoffBody{
			Type:    env.Type,
			Payload: env.Payload,
		}, sess.ClientName, client)
		if err != nil {
			s.sendError(client, env.RequestID, "HANDOFF_FAILED", err.Error())
			return
		}
		statusPayload := map[string]any{
			"handoffResult": ev,
		}
		if ev.RequestedDisplayMode != "" {
			statusPayload["requestedDisplayMode"] = ev.RequestedDisplayMode
			statusPayload["effectiveDisplayMode"] = ev.EffectiveDisplayMode
		}
		s.sendEnvelope(client, protocol.MsgStatusUpdate, env.RequestID, statusPayload)

	default:
		s.sendError(client, env.RequestID, "UNKNOWN_TYPE", fmt.Sprintf("unknown message type %q", env.Type))
	}
}

func (s *Server) handleWSBinary(client *wsClient, data []byte) {
	// Zero-copy QCF1 header validation (magic, frameType, codec, rotation, payloadLen).
	hdr, err := protocol.ValidateMediaFrameHeader(data)
	if err != nil {
		return
	}

	client.mu.RLock()
	authed := client.authenticated
	role := client.role
	client.mu.RUnlock()
	if !authed || role != protocol.RolePublisher {
		return
	}

	isVideo := hdr.FrameType == protocol.FrameTypeVideo
	isAudio := hdr.FrameType == protocol.FrameTypeAudio
	isVideoConfig := isVideo && hdr.IsConfig()
	isVideoKeyframe := isVideo && hdr.IsKeyframe()

	// Hot path uses hubMu.RLock() ONLY — zero write-lock contention during 60fps streaming!
	s.hubMu.RLock()
	if s.publisher != client {
		s.hubMu.RUnlock()
		return
	}
	viewers := make([]*wsClient, 0, len(s.clients))
	for c := range s.clients {
		if c == client {
			continue
		}
		c.mu.RLock()
		isViewer := c.authenticated && c.role == protocol.RoleViewer
		c.mu.RUnlock()
		if isViewer {
			viewers = append(viewers, c)
		}
	}
	s.hubMu.RUnlock()

	// Never overwrite cached video SPS/PPS config or keyframe with audio frames.
	if isVideoConfig {
		cp := make([]byte, len(data))
		copy(cp, data)
		s.setLatestConfigFrame(cp)
	} else if !isAudio && isVideoKeyframe {
		cp := make([]byte, len(data))
		copy(cp, data)
		s.setLatestKeyframe(cp)
	}

	if isAudio {
		for _, v := range viewers {
			v.enqueueAudio(data)
		}
		return
	}

	needKeyframe := false
	anyServerDrops := false
	for _, v := range viewers {
		dropped, reqKF := v.enqueueVideo(data, isVideoConfig, isVideoKeyframe)
		if dropped > 0 {
			s.recordServerDrops(v, dropped)
			anyServerDrops = true
		}
		if reqKF {
			needKeyframe = true
		}
	}

	if needKeyframe {
		s.requestKeyframeRateLimited(client, "viewer_backpressure")
	}
	if anyServerDrops {
		s.evaluateWorstCaseABR(client, viewers)
	}
}
