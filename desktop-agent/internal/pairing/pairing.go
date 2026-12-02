package pairing

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"math/big"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"

	"questcast-desktop/internal/protocol"
)

const (
	DefaultPINTTL              = 15 * time.Minute
	DefaultSessionTTL          = 2 * time.Hour
	MaxSessionLifetime         = 8 * time.Hour
	DefaultApprovalTimeout     = 25 * time.Second
	MaxFailedAttempts          = 5
	BaseLockoutDuration        = 2 * time.Second
	MaxLockoutDuration         = 5 * time.Minute
	OneTapMaxRequestsPerWindow = 5
	OneTapRateWindow           = 60 * time.Second
	TokenPrefix                = "qc_tok_"
	DeviceSecretPrefix         = "qc_sec_"
)

// Session represents an authenticated remote peer session.
type Session struct {
	Token        string    `json:"-"`
	TokenID      string    `json:"tokenId"`
	ClientID     string    `json:"clientId"`
	ClientName   string    `json:"clientName"`
	ClientType   string    `json:"clientType"`
	ClientIP     string    `json:"clientIp,omitempty"`
	Permissions  []string  `json:"permissions"`
	CreatedAt    time.Time `json:"createdAt"`
	ExpiresAt    time.Time `json:"expiresAt"`
	MaxExpiresAt time.Time `json:"maxExpiresAt"`
	LastActiveAt time.Time `json:"lastActiveAt"`
	IsLocal      bool      `json:"isLocal,omitempty"`
}

// TrustedDevice represents a persisted previously-paired remote peer.
type TrustedDevice struct {
	DeviceID         string `json:"deviceId"`
	OriginalName     string `json:"originalName"`
	CustomName       string `json:"customName"`
	DeviceType       string `json:"deviceType"`
	LastIP           string `json:"lastIp"`
	HttpPort         int    `json:"httpPort,omitempty"`
	Fingerprint      string `json:"fingerprint"`
	PairedAtMs       int64  `json:"pairedAtMs"`
	LastSeenMs       int64  `json:"lastSeenMs"`
	AllowControl     bool   `json:"allowControl"`
	DeviceSecretHash string `json:"deviceSecretHash,omitempty"`
	OutboundSecret   string `json:"outboundSecret,omitempty"`
	OutboundToken    string `json:"outboundToken,omitempty"`
}

// DisplayName returns the custom name if set, otherwise the original name or DeviceID.
func (td TrustedDevice) DisplayName() string {
	if s := strings.TrimSpace(td.CustomName); s != "" {
		return s
	}
	if s := strings.TrimSpace(td.OriginalName); s != "" {
		return s
	}
	return td.DeviceID
}

// PendingPair represents a pairing attempt awaiting local user confirmation.
type PendingPair struct {
	RequestID   string    `json:"requestId"`
	Mode        string    `json:"mode,omitempty"`
	ClientID    string    `json:"clientId"`
	ClientName  string    `json:"clientName"`
	ClientType  string    `json:"clientType"`
	ClientIP    string    `json:"clientIp"`
	ClientPort  int       `json:"clientPort,omitempty"`
	Fingerprint string    `json:"fingerprint"`
	WantControl bool      `json:"wantControl"`
	CreatedAt   time.Time `json:"createdAt"`
	ExpiresAt   time.Time `json:"expiresAt"`
}

type pairDecision struct {
	approve      bool
	grantControl bool
}

type pendingEntry struct {
	info       PendingPair
	decisionCh chan pairDecision
}

type failTracker struct {
	consecutive int
	lockCount   int
	lockedUntil time.Time
}

// Manager manages 6-digit PIN generation, anti-bruteforce validation, local approval,
// least-privilege session tokens, and revocation.
type Manager struct {
	mu sync.RWMutex

	// RequireApproval requires local user confirmation on valid PIN pairing requests.
	RequireApproval bool
	ApprovalTimeout time.Duration

	pin          string
	pinExpires   time.Time
	pinTTL       time.Duration
	sessionTTL   time.Duration
	maxSessionTT time.Duration
	nowFn        func() time.Time

	sessions      map[string]Session
	tokenByID     map[string]string
	pending       map[string]*pendingEntry
	ipFailures    map[string]*failTracker
	globalFails   failTracker
	oneTapHistory map[string][]time.Time

	trusted     map[string]TrustedDevice
	trustedPath string

	hostDeviceID   string
	hostDeviceName string
	onPendingPair  func(PendingPair)
}

// NewManager creates a PairingManager with a fresh cryptographically random 6-digit PIN.
func NewManager(pinTTL, sessionTTL time.Duration) *Manager {
	if pinTTL <= 0 {
		pinTTL = DefaultPINTTL
	}
	if sessionTTL <= 0 {
		sessionTTL = DefaultSessionTTL
	}
	maxLife := MaxSessionLifetime
	if sessionTTL > maxLife {
		maxLife = sessionTTL
	}
	m := &Manager{
		ApprovalTimeout: DefaultApprovalTimeout,
		pinTTL:          pinTTL,
		sessionTTL:      sessionTTL,
		maxSessionTT:    maxLife,
		nowFn:           time.Now,
		sessions:        make(map[string]Session),
		tokenByID:       make(map[string]string),
		pending:         make(map[string]*pendingEntry),
		ipFailures:      make(map[string]*failTracker),
		oneTapHistory:   make(map[string][]time.Time),
		trusted:         make(map[string]TrustedDevice),
	}
	m.refreshPINLocked()
	return m
}

// EnableTrustedPersistence binds trusted device storage to <configDir>/trusted_devices.json
// and loads any existing records from disk.
func (m *Manager) EnableTrustedPersistence(configDir string) error {
	dir := strings.TrimSpace(configDir)
	if dir == "" {
		return errors.New("pairing: empty configDir")
	}
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return fmt.Errorf("pairing: create config dir: %w", err)
	}
	path := filepath.Join(dir, "trusted_devices.json")

	m.mu.Lock()
	defer m.mu.Unlock()
	m.trustedPath = path

	raw, err := os.ReadFile(path)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil
		}
		return fmt.Errorf("pairing: read trusted devices: %w", err)
	}
	var list []TrustedDevice
	if err := json.Unmarshal(raw, &list); err != nil {
		// Corrupted file should not prevent startup; keep empty map.
		return nil
	}
	for _, td := range list {
		if id := strings.TrimSpace(td.DeviceID); id != "" {
			td.DeviceID = id
			m.trusted[id] = td
		}
	}
	return nil
}

// SetRequireApproval configures whether remote PIN pairings require local confirmation.
func (m *Manager) SetRequireApproval(require bool) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.RequireApproval = require
}

// ApprovalRequired reports whether local confirmation is required for PIN pairings.
func (m *Manager) ApprovalRequired() bool {
	m.mu.RLock()
	defer m.mu.RUnlock()
	return m.RequireApproval
}

// SetApprovalTimeout overrides the maximum wait duration for local pairing approval.
func (m *Manager) SetApprovalTimeout(d time.Duration) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if d > 0 {
		m.ApprovalTimeout = d
	}
}

// SetClock overrides the time source (used in unit tests).
func (m *Manager) SetClock(fn func() time.Time) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if fn == nil {
		m.nowFn = time.Now
		return
	}
	m.nowFn = fn
}

// SetHostIdentity sets the local host deviceId and deviceName returned in PairResponse.
func (m *Manager) SetHostIdentity(deviceID, deviceName string) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if id := strings.TrimSpace(deviceID); id != "" {
		m.hostDeviceID = id
	}
	if name := strings.TrimSpace(deviceName); name != "" {
		m.hostDeviceName = name
	}
}

// SetOnPendingPair registers a callback invoked whenever a valid PIN pairing awaits local approval.
func (m *Manager) SetOnPendingPair(fn func(PendingPair)) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.onPendingPair = fn
}

// CurrentPIN returns the active 6-digit PIN and its expiry time, regenerating if expired.
func (m *Manager) CurrentPIN() (string, time.Time) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.pin == "" || !m.nowFn().Before(m.pinExpires) {
		m.refreshPINLocked()
	}
	return m.pin, m.pinExpires
}

// RefreshPIN immediately rotates the 6-digit PIN and resets its expiry window.
func (m *Manager) RefreshPIN() (string, time.Time) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.refreshPINLocked()
	return m.pin, m.pinExpires
}

func (m *Manager) refreshPINLocked() {
	prev := m.pin
	next := generatePIN()
	for prev != "" && next == prev {
		next = generatePIN()
	}
	m.pin = next
	m.pinExpires = m.nowFn().Add(m.pinTTL)
}

func generatePIN() string {
	n, err := rand.Int(rand.Reader, big.NewInt(1000000))
	if err != nil {
		// crypto/rand failure should never happen on supported OSes, fail loudly.
		panic(fmt.Sprintf("pairing: crypto/rand failed: %v", err))
	}
	return fmt.Sprintf("%06d", n.Int64())
}

func generateToken() string {
	b := make([]byte, 24)
	if _, err := rand.Read(b); err != nil {
		panic(fmt.Sprintf("pairing: crypto/rand token failed: %v", err))
	}
	return TokenPrefix + hex.EncodeToString(b)
}

func generateDeviceSecret() string {
	b := make([]byte, 32) // 256-bit cryptographically random long-term device secret
	if _, err := rand.Read(b); err != nil {
		panic(fmt.Sprintf("pairing: crypto/rand deviceSecret failed: %v", err))
	}
	return DeviceSecretPrefix + hex.EncodeToString(b)
}

// GenerateDeviceSecret generates a fresh 256-bit cryptographically random device secret.
func GenerateDeviceSecret() string {
	return generateDeviceSecret()
}

func hashDeviceSecret(secret string) string {
	sum := sha256.Sum256([]byte(secret))
	return hex.EncodeToString(sum[:])
}

func generateRequestID() string {
	b := make([]byte, 8)
	if _, err := rand.Read(b); err != nil {
		panic(fmt.Sprintf("pairing: crypto/rand requestId failed: %v", err))
	}
	return "pair_" + hex.EncodeToString(b)
}

func computeTokenID(token string) string {
	sum := sha256.Sum256([]byte(token))
	return hex.EncodeToString(sum[:6])
}

func computeFingerprint(clientID, clientName, clientIP, requestID string) string {
	h := sha256.Sum256([]byte(clientID + "|" + clientName + "|" + clientIP + "|" + requestID))
	raw := strings.ToUpper(hex.EncodeToString(h[:4]))
	return raw[:4] + "-" + raw[4:8]
}

func computeDeviceFingerprint(deviceID, deviceType string) string {
	h := sha256.Sum256([]byte("trusted|" + deviceID + "|" + deviceType))
	raw := strings.ToUpper(hex.EncodeToString(h[:4]))
	return raw[:4] + "-" + raw[4:8]
}

func lockoutDurationForCount(lockCount int) time.Duration {
	if lockCount <= 0 {
		return BaseLockoutDuration
	}
	shift := lockCount - 1
	if shift > 10 {
		shift = 10
	}
	d := BaseLockoutDuration << shift
	if d > MaxLockoutDuration {
		return MaxLockoutDuration
	}
	return d
}

func cloneSession(s Session) Session {
	cp := s
	if s.Permissions != nil {
		cp.Permissions = append([]string(nil), s.Permissions...)
	}
	return cp
}

func defaultPermissions(grantControl bool) []string {
	perms := []string{
		protocol.CapCastReceive,
		protocol.CapCastSend,
		protocol.CapAppHandoff,
	}
	if grantControl {
		perms = append(perms, protocol.CapRemoteControl)
	}
	return perms
}

// Pair validates the submitted 6-digit PIN without a request context or client IP.
func (m *Manager) Pair(req protocol.PairRequest) protocol.PairResponse {
	return m.PairWithContext(context.Background(), req, "")
}

// PairWithContext validates either a ONE_TAP local-confirmation pairing request or a 6-digit PIN
// pairing request with anti-bruteforce, one-time PIN rotation, optional local confirmation,
// atomic mutual trust persistence, and least-privilege permissions.
func (m *Manager) PairWithContext(ctx context.Context, req protocol.PairRequest, clientIP string) protocol.PairResponse {
	clientIP = strings.TrimSpace(clientIP)
	ipKey := clientIP
	if ipKey == "" {
		ipKey = "unknown"
	}

	modeStr := strings.TrimSpace(req.Mode)
	submitted := strings.TrimSpace(req.PIN)
	isOneTap := strings.EqualFold(modeStr, "ONE_TAP") || (modeStr == "" && submitted == "")
	effectiveMode := "PIN"
	if isOneTap {
		effectiveMode = "ONE_TAP"
	}
	reciprocalSecret := strings.TrimSpace(req.ReciprocalDeviceSecret)
	clientPort := req.ClientPort
	if clientPort < 0 || clientPort > 65535 {
		clientPort = 0
	}

	m.mu.Lock()
	now := m.nowFn()

	if isOneTap {
		// One-tap rate limit: max 5 requests per 60s window per IP. Do NOT require or consume PIN.
		if retry := m.checkAndRecordOneTapLocked(ipKey, now); retry > 0 {
			m.mu.Unlock()
			return protocol.PairResponse{
				OK:           false,
				Error:        "too many one-tap pairing requests, please retry later",
				RateLimited:  true,
				RetryAfterMs: retry.Milliseconds(),
			}
		}
	} else {
		// 1. Check active PIN rate-limit backoff (per-IP and global).
		if retry := m.checkLockedLocked(ipKey, now); retry > 0 {
			m.mu.Unlock()
			return protocol.PairResponse{
				OK:           false,
				Error:        "too many failed PIN attempts, please retry later",
				RateLimited:  true,
				RetryAfterMs: retry.Milliseconds(),
			}
		}

		if len(submitted) != 6 || !isAllDigits(submitted) {
			resp := m.recordFailureLocked(ipKey, now, "invalid PIN format (expected 6 digits)")
			m.mu.Unlock()
			return resp
		}
		if m.pin == "" || !now.Before(m.pinExpires) {
			resp := m.recordFailureLocked(ipKey, now, "PIN expired, please refresh PIN on host device")
			m.mu.Unlock()
			return resp
		}
		if subtle.ConstantTimeCompare([]byte(submitted), []byte(m.pin)) != 1 {
			resp := m.recordFailureLocked(ipKey, now, "incorrect PIN")
			m.mu.Unlock()
			return resp
		}

		// 2. PIN verified! Reset failure trackers and immediately rotate PIN (one-time PIN).
		delete(m.ipFailures, ipKey)
		m.globalFails = failTracker{}
		m.refreshPINLocked()
	}

	clientID := strings.TrimSpace(req.ClientID)
	if clientID == "" {
		clientID = "unknown-client"
	}
	clientName := strings.TrimSpace(req.ClientName)
	if clientName == "" {
		clientName = "Remote Client"
	}
	clientType := strings.TrimSpace(req.ClientType)
	if clientType == "" {
		clientType = protocol.DeviceTypeWeb
	}

	if !m.RequireApproval {
		deviceSecret := generateDeviceSecret()
		secretHash := hashDeviceSecret(deviceSecret)
		sess := m.createSessionWithMutualLocked(clientID, clientName, clientType, clientIP, clientPort, req.WantControl, secretHash, reciprocalSecret, false, now)
		hostID, hostName := m.hostDeviceID, m.hostDeviceName
		m.mu.Unlock()
		return protocol.PairResponse{
			OK:           true,
			SessionToken: sess.Token,
			DeviceSecret: deviceSecret,
			DeviceID:     hostID,
			DeviceName:   hostName,
			DeviceType:   protocol.DeviceTypePC,
			ExpiresAtMs:  0,
			Permissions:  sess.Permissions,
		}
	}

	// 3. Require local user approval.
	timeout := m.ApprovalTimeout
	if timeout <= 0 {
		timeout = DefaultApprovalTimeout
	}
	reqID := generateRequestID()
	entry := &pendingEntry{
		info: PendingPair{
			RequestID:   reqID,
			Mode:        effectiveMode,
			ClientID:    clientID,
			ClientName:  clientName,
			ClientType:  clientType,
			ClientIP:    clientIP,
			ClientPort:  clientPort,
			Fingerprint: computeFingerprint(clientID, clientName, clientIP, reqID),
			WantControl: req.WantControl,
			CreatedAt:   now,
			ExpiresAt:   now.Add(timeout),
		},
		decisionCh: make(chan pairDecision, 1),
	}
	m.pending[reqID] = entry
	pendingInfo := entry.info
	onPending := m.onPendingPair
	m.mu.Unlock()

	if onPending != nil {
		onPending(pendingInfo)
	}

	timer := time.NewTimer(timeout)
	defer timer.Stop()

	select {
	case dec := <-entry.decisionCh:
		if !dec.approve {
			return protocol.PairResponse{
				OK:        false,
				Error:     "pairing request denied by local user",
				RequestID: reqID,
			}
		}
		deviceSecret := generateDeviceSecret()
		secretHash := hashDeviceSecret(deviceSecret)
		m.mu.Lock()
		sess := m.createSessionWithMutualLocked(clientID, clientName, clientType, clientIP, clientPort, dec.grantControl, secretHash, reciprocalSecret, false, m.nowFn())
		hostID, hostName := m.hostDeviceID, m.hostDeviceName
		m.mu.Unlock()
		return protocol.PairResponse{
			OK:           true,
			SessionToken: sess.Token,
			DeviceSecret: deviceSecret,
			DeviceID:     hostID,
			DeviceName:   hostName,
			DeviceType:   protocol.DeviceTypePC,
			ExpiresAtMs:  0,
			Permissions:  sess.Permissions,
			RequestID:    reqID,
		}

	case <-ctx.Done():
		m.mu.Lock()
		delete(m.pending, reqID)
		m.mu.Unlock()
		return protocol.PairResponse{
			OK:        false,
			Error:     "pairing request cancelled",
			RequestID: reqID,
		}

	case <-timer.C:
		m.mu.Lock()
		delete(m.pending, reqID)
		m.mu.Unlock()
		return protocol.PairResponse{
			OK:        false,
			Error:     "pairing approval timed out on host device",
			RequestID: reqID,
		}
	}
}

func (m *Manager) checkAndRecordOneTapLocked(ipKey string, now time.Time) time.Duration {
	if m.oneTapHistory == nil {
		m.oneTapHistory = make(map[string][]time.Time)
	}
	cutoff := now.Add(-OneTapRateWindow)
	hist := m.oneTapHistory[ipKey]
	kept := hist[:0]
	for _, ts := range hist {
		if ts.After(cutoff) {
			kept = append(kept, ts)
		}
	}
	if len(kept) >= OneTapMaxRequestsPerWindow {
		m.oneTapHistory[ipKey] = kept
		retry := kept[0].Add(OneTapRateWindow).Sub(now)
		if retry < time.Millisecond {
			retry = time.Millisecond
		}
		return retry
	}
	kept = append(kept, now)
	m.oneTapHistory[ipKey] = kept
	return 0
}

func isAllDigits(s string) bool {
	for i := 0; i < len(s); i++ {
		if s[i] < '0' || s[i] > '9' {
			return false
		}
	}
	return len(s) > 0
}

func (m *Manager) checkLockedLocked(ipKey string, now time.Time) time.Duration {
	var maxRetry time.Duration
	if now.Before(m.globalFails.lockedUntil) {
		if d := m.globalFails.lockedUntil.Sub(now); d > maxRetry {
			maxRetry = d
		}
	}
	if tr, ok := m.ipFailures[ipKey]; ok && now.Before(tr.lockedUntil) {
		if d := tr.lockedUntil.Sub(now); d > maxRetry {
			maxRetry = d
		}
	}
	return maxRetry
}

func (m *Manager) recordFailureLocked(ipKey string, now time.Time, baseErr string) protocol.PairResponse {
	tr, ok := m.ipFailures[ipKey]
	if !ok {
		tr = &failTracker{}
		m.ipFailures[ipKey] = tr
	}
	tr.consecutive++
	m.globalFails.consecutive++

	var lockout time.Duration
	triggered := false

	if tr.consecutive >= MaxFailedAttempts {
		tr.consecutive = 0
		tr.lockCount++
		d := lockoutDurationForCount(tr.lockCount)
		tr.lockedUntil = now.Add(d)
		if d > lockout {
			lockout = d
		}
		triggered = true
	}
	if m.globalFails.consecutive >= MaxFailedAttempts {
		m.globalFails.consecutive = 0
		m.globalFails.lockCount++
		d := lockoutDurationForCount(m.globalFails.lockCount)
		m.globalFails.lockedUntil = now.Add(d)
		if d > lockout {
			lockout = d
		}
		triggered = true
	}

	if triggered {
		m.refreshPINLocked()
		return protocol.PairResponse{
			OK:           false,
			Error:        "too many failed PIN attempts; PIN rotated",
			RateLimited:  true,
			RetryAfterMs: lockout.Milliseconds(),
		}
	}

	return protocol.PairResponse{
		OK:    false,
		Error: baseErr,
	}
}

// AuthWithDeviceSecret silently authenticates a previously trusted device using its
// persisted long-term deviceSecret, updating LastIP and LastSeenMs so IP changes never force re-pairing.
func (m *Manager) AuthWithDeviceSecret(req protocol.DeviceAuthRequest, clientIP string) protocol.PairResponse {
	deviceID := strings.TrimSpace(req.DeviceID)
	if deviceID == "" {
		deviceID = strings.TrimSpace(req.ClientID)
	}
	secret := strings.TrimSpace(req.DeviceSecret)
	clientIP = strings.TrimSpace(clientIP)

	untrustedResp := protocol.PairResponse{
		OK:    false,
		Code:  "DEVICE_UNTRUSTED",
		Error: "该设备已取消信任，请重新配对",
	}
	if deviceID == "" || secret == "" {
		return untrustedResp
	}

	m.mu.Lock()
	defer m.mu.Unlock()

	td, ok := m.trusted[deviceID]
	if !ok || td.DeviceSecretHash == "" {
		return untrustedResp
	}
	gotHash := hashDeviceSecret(secret)
	if subtle.ConstantTimeCompare([]byte(gotHash), []byte(td.DeviceSecretHash)) != 1 {
		return untrustedResp
	}

	now := m.nowFn()
	clientName := strings.TrimSpace(req.ClientName)
	if clientName == "" {
		clientName = td.OriginalName
	}
	if clientName == "" {
		clientName = "Remote Client"
	}
	clientType := strings.TrimSpace(req.ClientType)
	if clientType == "" {
		clientType = td.DeviceType
	}
	if clientType == "" {
		clientType = protocol.DeviceTypeWeb
	}
	if clientIP == "" {
		clientIP = td.LastIP
	}

	grantControl := td.AllowControl
	sess := m.createSessionLocked(deviceID, clientName, clientType, clientIP, grantControl, td.DeviceSecretHash, false, now)
	return protocol.PairResponse{
		OK:           true,
		SessionToken: sess.Token,
		DeviceID:     m.hostDeviceID,
		DeviceName:   m.hostDeviceName,
		DeviceType:   protocol.DeviceTypePC,
		ExpiresAtMs:  0,
		Permissions:  sess.Permissions,
	}
}

func (m *Manager) createSessionLocked(clientID, clientName, clientType, clientIP string, grantControl bool, secretHash string, isLocal bool, now time.Time) Session {
	return m.createSessionWithMutualLocked(clientID, clientName, clientType, clientIP, 0, grantControl, secretHash, "", isLocal, now)
}

func (m *Manager) createSessionWithMutualLocked(clientID, clientName, clientType, clientIP string, httpPort int, grantControl bool, secretHash, outboundSecret string, isLocal bool, now time.Time) Session {
	token := generateToken()
	tokenID := computeTokenID(token)
	// Sessions for trusted devices and local admin have no artificial 2h/8h expiration;
	// they remain valid until explicitly revoked or the device is untrusted.
	var expiresAt time.Time
	var maxExp time.Time
	displayName := clientName
	if !isLocal && clientID != "" {
		nowMs := now.UnixMilli()
		existing, exists := m.trusted[clientID]
		effectivePort := httpPort
		if effectivePort <= 0 || effectivePort > 65535 {
			if exists && existing.HttpPort > 0 {
				effectivePort = existing.HttpPort
			} else {
				effectivePort = protocol.DefaultHTTPPort
			}
		}
		td := TrustedDevice{
			DeviceID:         clientID,
			OriginalName:     clientName,
			CustomName:       "",
			DeviceType:       clientType,
			LastIP:           clientIP,
			HttpPort:         effectivePort,
			Fingerprint:      computeDeviceFingerprint(clientID, clientType),
			PairedAtMs:       nowMs,
			LastSeenMs:       nowMs,
			AllowControl:     grantControl,
			DeviceSecretHash: secretHash,
			OutboundSecret:   strings.TrimSpace(outboundSecret),
		}
		if exists {
			td.CustomName = existing.CustomName
			if existing.PairedAtMs > 0 {
				td.PairedAtMs = existing.PairedAtMs
			}
			if existing.Fingerprint != "" {
				td.Fingerprint = existing.Fingerprint
			}
			if td.DeviceSecretHash == "" {
				td.DeviceSecretHash = existing.DeviceSecretHash
			}
			if td.LastIP == "" {
				td.LastIP = existing.LastIP
			}
			if td.OutboundSecret == "" {
				td.OutboundSecret = existing.OutboundSecret
				td.OutboundToken = existing.OutboundToken
			}
		}
		if td.CustomName != "" {
			displayName = td.CustomName
		}
		m.trusted[clientID] = td
		_ = m.saveTrustedLocked()
	}

	sess := Session{
		Token:        token,
		TokenID:      tokenID,
		ClientID:     clientID,
		ClientName:   displayName,
		ClientType:   clientType,
		ClientIP:     clientIP,
		Permissions:  defaultPermissions(grantControl),
		CreatedAt:    now,
		ExpiresAt:    expiresAt,
		MaxExpiresAt: maxExp,
		LastActiveAt: now,
		IsLocal:      isLocal,
	}
	m.sessions[token] = sess
	m.tokenByID[tokenID] = token
	return cloneSession(sess)
}

// IssueLocalSession issues a full-privilege session for the authenticated local loopback admin console.
func (m *Manager) IssueLocalSession(clientID, clientName, clientIP string) Session {
	m.mu.Lock()
	defer m.mu.Unlock()
	if strings.TrimSpace(clientID) == "" {
		clientID = "local-admin-console"
	}
	if strings.TrimSpace(clientName) == "" {
		clientName = "Local Admin Console"
	}
	return m.createSessionLocked(clientID, clientName, protocol.DeviceTypePC, clientIP, true, "", true, m.nowFn())
}

// ListPending returns all currently waiting pairing approval requests.
func (m *Manager) ListPending() []PendingPair {
	m.mu.Lock()
	defer m.mu.Unlock()
	now := m.nowFn()
	out := make([]PendingPair, 0, len(m.pending))
	for id, entry := range m.pending {
		if !now.Before(entry.info.ExpiresAt) {
			delete(m.pending, id)
			continue
		}
		out = append(out, entry.info)
	}
	sort.Slice(out, func(i, j int) bool {
		return out[i].CreatedAt.Before(out[j].CreatedAt)
	})
	return out
}

// Approve approves a pending pairing request, optionally granting REMOTE_CONTROL permission.
func (m *Manager) Approve(requestID string, grantControl bool) bool {
	m.mu.Lock()
	entry, ok := m.pending[requestID]
	if !ok {
		m.mu.Unlock()
		return false
	}
	delete(m.pending, requestID)
	m.mu.Unlock()

	select {
	case entry.decisionCh <- pairDecision{approve: true, grantControl: grantControl}:
	default:
	}
	return true
}

// Deny rejects a pending pairing request.
func (m *Manager) Deny(requestID string) bool {
	m.mu.Lock()
	entry, ok := m.pending[requestID]
	if !ok {
		m.mu.Unlock()
		return false
	}
	delete(m.pending, requestID)
	m.mu.Unlock()

	select {
	case entry.decisionCh <- pairDecision{approve: false}:
	default:
	}
	return true
}

func sessionExpiredAt(sess Session, now time.Time) bool {
	if !sess.ExpiresAt.IsZero() && !now.Before(sess.ExpiresAt) {
		return true
	}
	if !sess.MaxExpiresAt.IsZero() && !now.Before(sess.MaxExpiresAt) {
		return true
	}
	return false
}

// VerifyToken checks whether a session token is valid, unexpired, and still trusted.
func (m *Manager) VerifyToken(token string) (Session, bool) {
	token = strings.TrimSpace(token)
	if token == "" {
		return Session{}, false
	}

	m.mu.Lock()
	defer m.mu.Unlock()

	sess, ok := m.sessions[token]
	if !ok {
		return Session{}, false
	}
	now := m.nowFn()
	if sessionExpiredAt(sess, now) {
		delete(m.sessions, token)
		delete(m.tokenByID, sess.TokenID)
		return Session{}, false
	}
	if !sess.IsLocal && sess.ClientID != "" {
		td, exists := m.trusted[sess.ClientID]
		if !exists {
			delete(m.sessions, token)
			delete(m.tokenByID, sess.TokenID)
			return Session{}, false
		}
		td.LastSeenMs = now.UnixMilli()
		m.trusted[sess.ClientID] = td
	}

	// Sliding expiration only applies if a bounded expiration was configured on the session.
	if !sess.ExpiresAt.IsZero() && !sess.MaxExpiresAt.IsZero() {
		renewed := now.Add(m.sessionTTL)
		if renewed.After(sess.MaxExpiresAt) {
			renewed = sess.MaxExpiresAt
		}
		if renewed.After(sess.ExpiresAt) {
			sess.ExpiresAt = renewed
		}
	}
	sess.LastActiveAt = now
	m.sessions[token] = sess
	return cloneSession(sess), true
}

// HasPermission verifies a session token and checks whether it holds the specified capability.
func (m *Manager) HasPermission(token, perm string) bool {
	sess, ok := m.VerifyToken(token)
	if !ok {
		return false
	}
	for _, p := range sess.Permissions {
		if p == perm {
			return true
		}
	}
	return false
}

// ListSessions returns all active, unexpired sessions sorted by most recently created first.
func (m *Manager) ListSessions() []Session {
	m.mu.Lock()
	defer m.mu.Unlock()
	now := m.nowFn()
	out := make([]Session, 0, len(m.sessions))
	for tok, sess := range m.sessions {
		if sessionExpiredAt(sess, now) {
			delete(m.sessions, tok)
			delete(m.tokenByID, sess.TokenID)
			continue
		}
		out = append(out, cloneSession(sess))
	}
	sort.Slice(out, func(i, j int) bool {
		return out[i].CreatedAt.After(out[j].CreatedAt)
	})
	return out
}

// RevokeToken invalidates a single session token.
func (m *Manager) RevokeToken(token string) bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	sess, ok := m.sessions[token]
	if !ok {
		return false
	}
	delete(m.sessions, token)
	delete(m.tokenByID, sess.TokenID)
	return true
}

// RevokeByTokenID invalidates a single session using its non-secret TokenID and returns the revoked raw token.
func (m *Manager) RevokeByTokenID(tokenID string) (string, bool) {
	m.mu.Lock()
	defer m.mu.Unlock()
	tok, ok := m.tokenByID[tokenID]
	if !ok {
		return "", false
	}
	delete(m.tokenByID, tokenID)
	delete(m.sessions, tok)
	return tok, true
}

// RevokeAll invalidates all active sessions.
func (m *Manager) RevokeAll() {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.sessions = make(map[string]Session)
	m.tokenByID = make(map[string]string)
}

// RevokePermissionAll strips a specific permission (e.g. REMOTE_CONTROL) from all active sessions.
func (m *Manager) RevokePermissionAll(perm string) int {
	m.mu.Lock()
	defer m.mu.Unlock()
	updated := 0
	for tok, sess := range m.sessions {
		filtered := make([]string, 0, len(sess.Permissions))
		removed := false
		for _, p := range sess.Permissions {
			if p == perm {
				removed = true
				continue
			}
			filtered = append(filtered, p)
		}
		if removed {
			sess.Permissions = filtered
			m.sessions[tok] = sess
			updated++
		}
	}
	return updated
}

// ActiveSessionCount returns the number of currently valid, unexpired sessions.
func (m *Manager) ActiveSessionCount() int {
	m.mu.Lock()
	defer m.mu.Unlock()
	now := m.nowFn()
	for tok, sess := range m.sessions {
		if sessionExpiredAt(sess, now) {
			delete(m.sessions, tok)
			delete(m.tokenByID, sess.TokenID)
		}
	}
	return len(m.sessions)
}

// ListTrustedDevices returns all persisted trusted devices sorted by most recently seen first.
func (m *Manager) ListTrustedDevices() []TrustedDevice {
	m.mu.RLock()
	defer m.mu.RUnlock()
	out := make([]TrustedDevice, 0, len(m.trusted))
	for _, td := range m.trusted {
		out = append(out, td)
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].LastSeenMs != out[j].LastSeenMs {
			return out[i].LastSeenMs > out[j].LastSeenMs
		}
		if out[i].PairedAtMs != out[j].PairedAtMs {
			return out[i].PairedAtMs > out[j].PairedAtMs
		}
		return out[i].DeviceID < out[j].DeviceID
	})
	return out
}

// RegisterMutualOutbound atomically persists BOTH inbound verification (DeviceSecretHash from
// reciprocalInboundSecret so the remote peer can call this PC anytime) AND outbound credentials
// (OutboundSecret & OutboundToken so this PC can call the remote peer anytime without re-pairing).
func (m *Manager) RegisterMutualOutbound(deviceID, deviceName, deviceType, ip string, port int, outboundSecret, outboundToken, reciprocalInboundSecret string, allowControl bool) TrustedDevice {
	id := strings.TrimSpace(deviceID)
	if id == "" {
		id = "peer-" + strings.TrimSpace(ip)
	}
	name := strings.TrimSpace(deviceName)
	if name == "" {
		name = id
	}
	dtype := strings.TrimSpace(deviceType)
	if dtype == "" {
		dtype = protocol.DeviceTypePhone
	}
	ip = strings.TrimSpace(ip)
	if port <= 0 || port > 65535 {
		port = protocol.DefaultHTTPPort
	}
	outSec := strings.TrimSpace(outboundSecret)
	outTok := strings.TrimSpace(outboundToken)
	inSec := strings.TrimSpace(reciprocalInboundSecret)

	m.mu.Lock()
	defer m.mu.Unlock()

	nowMs := m.nowFn().UnixMilli()
	existing, exists := m.trusted[id]
	td := TrustedDevice{
		DeviceID:       id,
		OriginalName:   name,
		CustomName:     "",
		DeviceType:     dtype,
		LastIP:         ip,
		HttpPort:       port,
		Fingerprint:    computeDeviceFingerprint(id, dtype),
		PairedAtMs:     nowMs,
		LastSeenMs:     nowMs,
		AllowControl:   allowControl,
		OutboundSecret: outSec,
		OutboundToken:  outTok,
	}
	if inSec != "" {
		td.DeviceSecretHash = hashDeviceSecret(inSec)
	}
	if exists {
		td.CustomName = existing.CustomName
		if existing.PairedAtMs > 0 {
			td.PairedAtMs = existing.PairedAtMs
		}
		if existing.Fingerprint != "" {
			td.Fingerprint = existing.Fingerprint
		}
		if td.DeviceSecretHash == "" {
			td.DeviceSecretHash = existing.DeviceSecretHash
		}
		if td.OutboundSecret == "" {
			td.OutboundSecret = existing.OutboundSecret
		}
		if td.OutboundToken == "" {
			td.OutboundToken = existing.OutboundToken
		}
		if td.LastIP == "" {
			td.LastIP = existing.LastIP
		}
	}
	m.trusted[id] = td
	_ = m.saveTrustedLocked()
	return td
}

// GetTrustedDevice returns a persisted trusted device by DeviceID.
func (m *Manager) GetTrustedDevice(deviceID string) (TrustedDevice, bool) {
	id := strings.TrimSpace(deviceID)
	if id == "" {
		return TrustedDevice{}, false
	}
	m.mu.RLock()
	defer m.mu.RUnlock()
	td, ok := m.trusted[id]
	return td, ok
}

// FindTrustedByIP looks up the most recently seen trusted device matching the given IP address.
func (m *Manager) FindTrustedByIP(ip string) (TrustedDevice, bool) {
	target := strings.TrimSpace(ip)
	if target == "" {
		return TrustedDevice{}, false
	}
	m.mu.RLock()
	defer m.mu.RUnlock()
	var best TrustedDevice
	found := false
	for _, td := range m.trusted {
		if strings.EqualFold(strings.TrimSpace(td.LastIP), target) {
			if !found || td.LastSeenMs > best.LastSeenMs {
				best = td
				found = true
			}
		}
	}
	return best, found
}

// UpdateOutboundSession updates the cached outbound session token and last known IP/port for a trusted device.
func (m *Manager) UpdateOutboundSession(deviceID, ip string, port int, token string) bool {
	id := strings.TrimSpace(deviceID)
	if id == "" {
		return false
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	td, ok := m.trusted[id]
	if !ok {
		return false
	}
	if s := strings.TrimSpace(ip); s != "" {
		td.LastIP = s
	}
	if port > 0 && port <= 65535 {
		td.HttpPort = port
	}
	td.OutboundToken = strings.TrimSpace(token)
	td.LastSeenMs = m.nowFn().UnixMilli()
	m.trusted[id] = td
	_ = m.saveTrustedLocked()
	return true
}

// RenameTrustedDevice sets a custom display name for a trusted device and updates active sessions.
func (m *Manager) RenameTrustedDevice(deviceID, customName string) (TrustedDevice, bool) {
	id := strings.TrimSpace(deviceID)
	if id == "" {
		return TrustedDevice{}, false
	}
	name := strings.TrimSpace(customName)
	if len(name) > 64 {
		name = name[:64]
	}

	m.mu.Lock()
	defer m.mu.Unlock()
	td, ok := m.trusted[id]
	if !ok {
		return TrustedDevice{}, false
	}
	td.CustomName = name
	m.trusted[id] = td

	displayName := td.OriginalName
	if td.CustomName != "" {
		displayName = td.CustomName
	}
	for tok, sess := range m.sessions {
		if sess.ClientID == id {
			sess.ClientName = displayName
			m.sessions[tok] = sess
		}
	}
	_ = m.saveTrustedLocked()
	return td, true
}

// UntrustDevice removes the trusted device record AND revokes all active sessions matching deviceID.
// Returns the revoked raw session tokens and whether the device existed (trusted or active session).
func (m *Manager) UntrustDevice(deviceID string) ([]string, bool) {
	id := strings.TrimSpace(deviceID)
	if id == "" {
		return nil, false
	}

	m.mu.Lock()
	defer m.mu.Unlock()

	_, existed := m.trusted[id]
	if existed {
		delete(m.trusted, id)
	}

	var revoked []string
	for tok, sess := range m.sessions {
		if sess.ClientID == id {
			revoked = append(revoked, tok)
			delete(m.sessions, tok)
			delete(m.tokenByID, sess.TokenID)
			existed = true
		}
	}
	if existed {
		_ = m.saveTrustedLocked()
	}
	return revoked, existed
}

func (m *Manager) saveTrustedLocked() error {
	if m.trustedPath == "" {
		return nil
	}
	list := make([]TrustedDevice, 0, len(m.trusted))
	for _, td := range m.trusted {
		list = append(list, td)
	}
	sort.Slice(list, func(i, j int) bool {
		return list[i].DeviceID < list[j].DeviceID
	})
	raw, err := json.MarshalIndent(list, "", "  ")
	if err != nil {
		return err
	}
	raw = append(raw, '\n')

	dir := filepath.Dir(m.trustedPath)
	tmp, err := os.CreateTemp(dir, "trusted-devices-*.tmp")
	if err != nil {
		return err
	}
	tmpName := tmp.Name()
	cleanup := true
	defer func() {
		if cleanup {
			_ = os.Remove(tmpName)
		}
	}()
	if _, err := tmp.Write(raw); err != nil {
		_ = tmp.Close()
		return err
	}
	if err := tmp.Sync(); err != nil {
		_ = tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	if err := os.Rename(tmpName, m.trustedPath); err != nil {
		_ = os.Remove(m.trustedPath)
		if err2 := os.Rename(tmpName, m.trustedPath); err2 != nil {
			return err2
		}
	}
	cleanup = false
	return nil
}
