package discovery

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"sort"
	"sync"
	"time"

	"questcast-desktop/internal/protocol"
)

const (
	DefaultBroadcastInterval = 2 * time.Second
	DefaultPeerTTL           = 8 * time.Second
	DefaultProbeRateLimit    = 500 * time.Millisecond
	MaxPeers                 = 64
)

// Config configures the UDP LAN discovery engine.
type Config struct {
	Port              int
	BroadcastInterval time.Duration
	PeerTTL           time.Duration
	SelfInfo          func() protocol.DiscoveryPacket
	ExtraTargets      []*net.UDPAddr // Optional extra unicast targets (useful for unit tests)
	DisableBroadcast  bool           // Optional: skip LAN broadcast (useful for isolated unit tests)
	Logf              func(format string, args ...any)
}

// Engine broadcasts periodic UDP ANNOUNCE beacons, sends PROBE packets on startup,
// responds immediately to incoming PROBE requests, and maintains a thread-safe peer table.
type Engine struct {
	cfg            Config
	conn           *net.UDPConn
	mu             sync.RWMutex
	peers          map[string]protocol.PeerInfo
	lastProbeReply map[string]time.Time

	cancel context.CancelFunc
	wg     sync.WaitGroup
	nowFn  func() time.Time
}

// NewEngine creates a new LAN discovery engine.
func NewEngine(cfg Config) *Engine {
	if cfg.Port < 0 {
		cfg.Port = protocol.DefaultDiscoveryPort
	}
	if cfg.BroadcastInterval <= 0 {
		cfg.BroadcastInterval = DefaultBroadcastInterval
	}
	if cfg.PeerTTL <= 0 {
		cfg.PeerTTL = DefaultPeerTTL
	}
	if cfg.Logf == nil {
		cfg.Logf = func(string, ...any) {}
	}
	return &Engine{
		cfg:            cfg,
		peers:          make(map[string]protocol.PeerInfo),
		lastProbeReply: make(map[string]time.Time),
		nowFn:          time.Now,
	}
}

// LocalPort returns the actual bound UDP port (useful when started with Port == 0).
func (e *Engine) LocalPort() int {
	if e.conn == nil {
		return e.cfg.Port
	}
	if addr, ok := e.conn.LocalAddr().(*net.UDPAddr); ok {
		return addr.Port
	}
	return e.cfg.Port
}

// Start binds the UDP socket and begins discovery listening and periodic broadcasting.
func (e *Engine) Start(ctx context.Context) error {
	addr := &net.UDPAddr{
		IP:   net.IPv4zero,
		Port: e.cfg.Port,
	}
	conn, err := net.ListenUDP("udp4", addr)
	if err != nil {
		return fmt.Errorf("discovery: listen udp :%d failed: %w", e.cfg.Port, err)
	}
	e.conn = conn

	runCtx, cancel := context.WithCancel(ctx)
	e.cancel = cancel

	e.wg.Add(2)
	go e.listenLoop(runCtx)
	go e.broadcastLoop(runCtx)

	// Immediate PROBE + ANNOUNCE on startup so peers discover us without waiting 2s.
	_ = e.SendProbe()
	_ = e.SendAnnounce()

	return nil
}

// Stop shuts down the UDP socket and waits for background goroutines to exit.
func (e *Engine) Stop() error {
	if e.cancel != nil {
		e.cancel()
	}
	var err error
	if e.conn != nil {
		err = e.conn.Close()
	}
	e.wg.Wait()
	return err
}

func (e *Engine) buildPacket(msgType string) (protocol.DiscoveryPacket, []byte, error) {
	var pkt protocol.DiscoveryPacket
	if e.cfg.SelfInfo != nil {
		pkt = e.cfg.SelfInfo()
	}
	pkt.Type = msgType
	pkt.ProtocolVersion = protocol.ProtocolVersion
	pkt.TimestampMs = e.nowFn().UnixMilli()
	if pkt.HTTPPort == 0 {
		pkt.HTTPPort = protocol.DefaultHTTPPort
	}
	if pkt.Capabilities == nil {
		pkt.Capabilities = []string{}
	}
	raw, err := json.Marshal(pkt)
	return pkt, raw, err
}

// SendProbe broadcasts a PROBE packet to discover active peers immediately.
func (e *Engine) SendProbe() error {
	_, raw, err := e.buildPacket(protocol.DiscoveryTypeProbe)
	if err != nil {
		return err
	}
	return e.sendToTargets(raw)
}

// SendAnnounce broadcasts an ANNOUNCE beacon packet.
func (e *Engine) SendAnnounce() error {
	_, raw, err := e.buildPacket(protocol.DiscoveryTypeAnnounce)
	if err != nil {
		return err
	}
	return e.sendToTargets(raw)
}

func (e *Engine) sendToTargets(raw []byte) error {
	if e.conn == nil {
		return errors.New("discovery: engine not started")
	}
	var targets []*net.UDPAddr
	if !e.cfg.DisableBroadcast {
		targetPort := e.cfg.Port
		if targetPort == 0 {
			targetPort = protocol.DefaultDiscoveryPort
		}
		targets = append(targets, BroadcastAddrs(targetPort)...)
	}
	targets = append(targets, e.cfg.ExtraTargets...)

	var firstErr error
	for _, dst := range targets {
		if _, err := e.conn.WriteToUDP(raw, dst); err != nil && firstErr == nil {
			firstErr = err
		}
	}
	return firstErr
}

func (e *Engine) broadcastLoop(ctx context.Context) {
	defer e.wg.Done()
	ticker := time.NewTicker(e.cfg.BroadcastInterval)
	defer ticker.Stop()

	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			e.PruneExpired()
			_ = e.SendAnnounce()
		}
	}
}

func (e *Engine) listenLoop(ctx context.Context) {
	defer e.wg.Done()
	buf := make([]byte, 8192)

	for {
		select {
		case <-ctx.Done():
			return
		default:
		}

		_ = e.conn.SetReadDeadline(time.Now().Add(500 * time.Millisecond))
		n, remoteAddr, err := e.conn.ReadFromUDP(buf)
		if err != nil {
			if ne, ok := err.(net.Error); ok && ne.Timeout() {
				continue
			}
			if ctx.Err() != nil || errors.Is(err, net.ErrClosed) {
				return
			}
			e.cfg.Logf("discovery: transient udp read error: %v", err)
			select {
			case <-ctx.Done():
				return
			case <-time.After(50 * time.Millisecond):
			}
			continue
		}
		if n == 0 || remoteAddr == nil {
			continue
		}

		e.handlePacket(buf[:n], remoteAddr)
	}
}

func isPrivateOrLoopbackIP(ip net.IP) bool {
	if ip == nil {
		return false
	}
	return ip.IsLoopback() || ip.IsPrivate() || ip.IsLinkLocalUnicast()
}

func (e *Engine) allowProbeReply(remoteIP net.IP) bool {
	if !isPrivateOrLoopbackIP(remoteIP) {
		return false
	}
	ipStr := remoteIP.String()
	now := e.nowFn()

	e.mu.Lock()
	defer e.mu.Unlock()
	if e.lastProbeReply == nil {
		e.lastProbeReply = make(map[string]time.Time)
	}
	if last, ok := e.lastProbeReply[ipStr]; ok && now.Sub(last) < DefaultProbeRateLimit {
		return false
	}
	if len(e.lastProbeReply) >= MaxPeers {
		cutoff := now.Add(-10 * DefaultProbeRateLimit)
		for k, ts := range e.lastProbeReply {
			if ts.Before(cutoff) {
				delete(e.lastProbeReply, k)
			}
		}
		if len(e.lastProbeReply) >= MaxPeers {
			// Evict oldest rate-limit entry to bound memory.
			var oldestKey string
			var oldestTs time.Time
			first := true
			for k, ts := range e.lastProbeReply {
				if first || ts.Before(oldestTs) {
					oldestKey = k
					oldestTs = ts
					first = false
				}
			}
			if oldestKey != "" {
				delete(e.lastProbeReply, oldestKey)
			}
		}
	}
	e.lastProbeReply[ipStr] = now
	return true
}

func (e *Engine) handlePacket(data []byte, remoteAddr *net.UDPAddr) {
	var pkt protocol.DiscoveryPacket
	if err := json.Unmarshal(data, &pkt); err != nil {
		return
	}
	if pkt.DeviceID == "" {
		return
	}

	var selfID string
	if e.cfg.SelfInfo != nil {
		selfID = e.cfg.SelfInfo().DeviceID
	}
	if selfID != "" && pkt.DeviceID == selfID {
		return
	}

	nowMs := e.nowFn().UnixMilli()
	port := pkt.HTTPPort
	if port <= 0 {
		port = protocol.DefaultHTTPPort
	}
	caps := pkt.Capabilities
	if caps == nil {
		caps = []string{}
	}

	peer := protocol.PeerInfo{
		DeviceID:        pkt.DeviceID,
		DeviceName:      pkt.DeviceName,
		DeviceType:      pkt.DeviceType,
		IP:              remoteAddr.IP.String(),
		HTTPPort:        port,
		ProtocolVersion: pkt.ProtocolVersion,
		Capabilities:    caps,
		Streaming:       pkt.Streaming,
		ControlEnabled:  pkt.ControlEnabled,
		LastSeenMs:      nowMs,
	}

	e.mu.Lock()
	if _, exists := e.peers[peer.DeviceID]; !exists && len(e.peers) >= MaxPeers {
		var stalestID string
		var stalestTs int64
		first := true
		for id, p := range e.peers {
			if first || p.LastSeenMs < stalestTs || (p.LastSeenMs == stalestTs && id < stalestID) {
				stalestID = id
				stalestTs = p.LastSeenMs
				first = false
			}
		}
		if stalestID != "" {
			delete(e.peers, stalestID)
		}
	}
	e.peers[peer.DeviceID] = peer
	e.mu.Unlock()

	if pkt.Type == protocol.DiscoveryTypeProbe && e.conn != nil && e.allowProbeReply(remoteAddr.IP) {
		if _, raw, err := e.buildPacket(protocol.DiscoveryTypeAnnounce); err == nil {
			_, _ = e.conn.WriteToUDP(raw, remoteAddr)
		}
	}
}

// PruneExpired removes peers that have not sent a heartbeat within PeerTTL.
func (e *Engine) PruneExpired() {
	cutoff := e.nowFn().Add(-e.cfg.PeerTTL).UnixMilli()
	e.mu.Lock()
	defer e.mu.Unlock()
	for id, p := range e.peers {
		if p.LastSeenMs < cutoff {
			delete(e.peers, id)
		}
	}
}

// Peers returns a sorted snapshot of currently live LAN peers.
func (e *Engine) Peers() []protocol.PeerInfo {
	e.PruneExpired()

	e.mu.RLock()
	out := make([]protocol.PeerInfo, 0, len(e.peers))
	for _, p := range e.peers {
		out = append(out, p)
	}
	e.mu.RUnlock()

	sort.Slice(out, func(i, j int) bool {
		if out[i].DeviceName != out[j].DeviceName {
			return out[i].DeviceName < out[j].DeviceName
		}
		return out[i].DeviceID < out[j].DeviceID
	})
	return out
}

// BroadcastAddrs returns 255.255.255.255:port plus directed subnet broadcast addresses
// for all active non-loopback IPv4 network interfaces.
func BroadcastAddrs(port int) []*net.UDPAddr {
	seen := make(map[string]struct{})
	add := func(ip net.IP, out *[]*net.UDPAddr) {
		v4 := ip.To4()
		if v4 == nil {
			return
		}
		s := v4.String()
		if _, exists := seen[s]; exists {
			return
		}
		seen[s] = struct{}{}
		*out = append(*out, &net.UDPAddr{IP: append(net.IP(nil), v4...), Port: port})
	}

	var result []*net.UDPAddr
	add(net.IPv4bcast, &result)

	ifaces, err := net.Interfaces()
	if err != nil {
		return result
	}
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		if iface.Flags&net.FlagBroadcast == 0 {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		for _, a := range addrs {
			ipNet, ok := a.(*net.IPNet)
			if !ok {
				continue
			}
			ip4 := ipNet.IP.To4()
			if ip4 == nil || len(ipNet.Mask) != net.IPv4len {
				continue
			}
			bcast := make(net.IP, net.IPv4len)
			for i := 0; i < net.IPv4len; i++ {
				bcast[i] = ip4[i] | ^ipNet.Mask[i]
			}
			add(bcast, &result)
		}
	}
	return result
}

// LocalLANIP returns the best active private/LAN IPv4 address for this machine.
func LocalLANIP() string {
	// First try dialing a UDP socket (no packets sent) to find the preferred outbound interface.
	if conn, err := net.Dial("udp4", "192.0.2.1:80"); err == nil {
		if localAddr, ok := conn.LocalAddr().(*net.UDPAddr); ok {
			ip := localAddr.IP.To4()
			_ = conn.Close()
			if ip != nil && !ip.IsLoopback() && !ip.IsLinkLocalUnicast() {
				return ip.String()
			}
		} else {
			_ = conn.Close()
		}
	}

	ifaces, err := net.Interfaces()
	if err != nil {
		return "127.0.0.1"
	}
	var fallback string
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		for _, a := range addrs {
			ipNet, ok := a.(*net.IPNet)
			if !ok {
				continue
			}
			ip4 := ipNet.IP.To4()
			if ip4 == nil || ip4.IsLoopback() || ip4.IsLinkLocalUnicast() {
				continue
			}
			if ip4.IsPrivate() {
				return ip4.String()
			}
			if fallback == "" {
				fallback = ip4.String()
			}
		}
	}
	if fallback != "" {
		return fallback
	}
	return "127.0.0.1"
}
