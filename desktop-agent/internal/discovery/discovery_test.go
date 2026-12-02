package discovery

import (
	"context"
	"encoding/json"
	"fmt"
	"net"
	"testing"
	"time"

	"questcast-desktop/internal/protocol"
)

func TestDiscoveryProbeAndPeerExpiry(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	// Start Node B first on an ephemeral UDP port
	nodeB := NewEngine(Config{
		Port:              0,
		BroadcastInterval: 5 * time.Second,
		PeerTTL:           300 * time.Millisecond,
		DisableBroadcast:  true,
		SelfInfo: func() protocol.DiscoveryPacket {
			return protocol.DiscoveryPacket{
				DeviceID:       "quest-node-b",
				DeviceName:     "Living Room Quest 3",
				DeviceType:     protocol.DeviceTypeQuest,
				HTTPPort:       18765,
				Capabilities:   []string{protocol.CapCastSend, protocol.CapRemoteControl},
				Streaming:      true,
				ControlEnabled: true,
			}
		},
	})
	if err := nodeB.Start(ctx); err != nil {
		t.Fatalf("nodeB start failed: %v", err)
	}
	defer func() { _ = nodeB.Stop() }()

	// Start Node A targeting Node B's loopback UDP port
	nodeA := NewEngine(Config{
		Port:              0,
		BroadcastInterval: 5 * time.Second,
		PeerTTL:           300 * time.Millisecond,
		DisableBroadcast:  true,
		ExtraTargets: []*net.UDPAddr{
			{IP: net.ParseIP("127.0.0.1"), Port: nodeB.LocalPort()},
		},
		SelfInfo: func() protocol.DiscoveryPacket {
			return protocol.DiscoveryPacket{
				DeviceID:   "pc-node-a",
				DeviceName: "Dev Desktop",
				DeviceType: protocol.DeviceTypePC,
				HTTPPort:   18765,
			}
		},
	})
	if err := nodeA.Start(ctx); err != nil {
		t.Fatalf("nodeA start failed: %v", err)
	}
	defer func() { _ = nodeA.Stop() }()

	// Wait up to 2s for PROBE -> ANNOUNCE handshake to populate both peer tables
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if len(nodeA.Peers()) == 1 && len(nodeB.Peers()) == 1 {
			break
		}
		time.Sleep(25 * time.Millisecond)
	}

	peersA := nodeA.Peers()
	if len(peersA) != 1 || peersA[0].DeviceID != "quest-node-b" || !peersA[0].Streaming {
		t.Fatalf("nodeA expected to discover nodeB, got %+v", peersA)
	}
	peersB := nodeB.Peers()
	if len(peersB) != 1 || peersB[0].DeviceID != "pc-node-a" {
		t.Fatalf("nodeB expected to discover nodeA, got %+v", peersB)
	}

	// Verify self packet is ignored
	nodeA.handlePacket([]byte(`{"type":"ANNOUNCE","deviceId":"pc-node-a","deviceName":"Self"}`), &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 12345})
	for _, p := range nodeA.Peers() {
		if p.DeviceID == "pc-node-a" {
			t.Fatalf("nodeA should ignore its own deviceId")
		}
	}

	// Wait past PeerTTL (300ms) -> peers expire cleanly
	time.Sleep(420 * time.Millisecond)
	if len(nodeA.Peers()) != 0 {
		t.Fatalf("expected nodeA peers to expire after TTL, still have %+v", nodeA.Peers())
	}
}

func TestBroadcastAddrsAndLocalLANIP(t *testing.T) {
	addrs := BroadcastAddrs(protocol.DefaultDiscoveryPort)
	if len(addrs) == 0 {
		t.Fatalf("expected at least 255.255.255.255 in BroadcastAddrs")
	}
	foundGlobal := false
	for _, a := range addrs {
		if a.IP.String() == "255.255.255.255" && a.Port == protocol.DefaultDiscoveryPort {
			foundGlobal = true
		}
	}
	if !foundGlobal {
		t.Fatalf("missing 255.255.255.255:%d in BroadcastAddrs: %+v", protocol.DefaultDiscoveryPort, addrs)
	}

	ip := LocalLANIP()
	if net.ParseIP(ip) == nil {
		t.Fatalf("LocalLANIP returned invalid IP: %q", ip)
	}
}

func TestDiscoveryMax64PeersCapAndEviction(t *testing.T) {
	now := time.Date(2026, 11, 27, 12, 0, 0, 0, time.UTC)
	eng := NewEngine(Config{
		PeerTTL:          10 * time.Minute,
		DisableBroadcast: true,
		SelfInfo: func() protocol.DiscoveryPacket {
			return protocol.DiscoveryPacket{DeviceID: "self-pc", DeviceName: "Self"}
		},
	})
	eng.nowFn = func() time.Time { return now }

	// Inject 70 distinct peers with strictly increasing timestamps
	for i := 0; i < 70; i++ {
		now = now.Add(10 * time.Millisecond)
		pkt, _ := json.Marshal(protocol.DiscoveryPacket{
			Type:       protocol.DiscoveryTypeAnnounce,
			DeviceID:   fmt.Sprintf("peer-%03d", i),
			DeviceName: fmt.Sprintf("Peer %03d", i),
			DeviceType: protocol.DeviceTypeQuest,
			HTTPPort:   18765,
		})
		eng.handlePacket(pkt, &net.UDPAddr{IP: net.ParseIP("192.168.1.50"), Port: 18766})
	}

	peers := eng.Peers()
	if len(peers) != MaxPeers {
		t.Fatalf("expected peer table capped at %d, got %d", MaxPeers, len(peers))
	}
	// The 6 stalest peers (peer-000 .. peer-005) must have been evicted
	found := make(map[string]bool, len(peers))
	for _, p := range peers {
		found[p.DeviceID] = true
	}
	for i := 0; i < 6; i++ {
		id := fmt.Sprintf("peer-%03d", i)
		if found[id] {
			t.Fatalf("expected stalest peer %s to be evicted", id)
		}
	}
	for i := 6; i < 70; i++ {
		id := fmt.Sprintf("peer-%03d", i)
		if !found[id] {
			t.Fatalf("expected newer peer %s to be retained", id)
		}
	}
}

func TestDiscoveryProbePrivateIPGuardAndRateLimit(t *testing.T) {
	now := time.Date(2026, 11, 27, 12, 0, 0, 0, time.UTC)
	eng := NewEngine(Config{
		DisableBroadcast: true,
		SelfInfo: func() protocol.DiscoveryPacket {
			return protocol.DiscoveryPacket{DeviceID: "self-pc", DeviceName: "Self"}
		},
	})
	eng.nowFn = func() time.Time { return now }

	// 1. Public internet IP must NEVER be allowed to elicit a PROBE reply (anti-reflection)
	if eng.allowProbeReply(net.ParseIP("8.8.8.8")) {
		t.Fatalf("expected public IP 8.8.8.8 to be denied PROBE reply")
	}
	if eng.allowProbeReply(net.ParseIP("1.1.1.1")) {
		t.Fatalf("expected public IP 1.1.1.1 to be denied PROBE reply")
	}

	// 2. Private LAN IP is allowed once per 500ms
	lanIP := net.ParseIP("192.168.1.99")
	if !eng.allowProbeReply(lanIP) {
		t.Fatalf("expected first PROBE from private LAN IP to be allowed")
	}
	now = now.Add(200 * time.Millisecond)
	if eng.allowProbeReply(lanIP) {
		t.Fatalf("expected second PROBE within 500ms from same IP to be rate-limited")
	}
	// A different LAN IP is allowed independently
	if !eng.allowProbeReply(net.ParseIP("10.0.0.5")) {
		t.Fatalf("expected different private IP to be allowed")
	}
	// After 500ms window elapses, original LAN IP is allowed again
	now = now.Add(350 * time.Millisecond)
	if !eng.allowProbeReply(lanIP) {
		t.Fatalf("expected PROBE after 500ms cooldown to be allowed again")
	}

	// 3. Live UDP loopback check: burst of 5 PROBEs elicits only 1 ANNOUNCE reply within 500ms
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	responder := NewEngine(Config{
		Port:              0,
		BroadcastInterval: 10 * time.Second,
		DisableBroadcast:  true,
		SelfInfo: func() protocol.DiscoveryPacket {
			return protocol.DiscoveryPacket{
				DeviceID:   "pc-responder",
				DeviceName: "Responder PC",
				DeviceType: protocol.DeviceTypePC,
				HTTPPort:   18765,
			}
		},
	})
	if err := responder.Start(ctx); err != nil {
		t.Fatalf("responder Start failed: %v", err)
	}
	defer func() { _ = responder.Stop() }()

	probeSock, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 0})
	if err != nil {
		t.Fatalf("listen probeSock: %v", err)
	}
	defer probeSock.Close()

	dst := &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: responder.LocalPort()}
	probeBytes, _ := json.Marshal(protocol.DiscoveryPacket{
		Type:       protocol.DiscoveryTypeProbe,
		DeviceID:   "quest-prober",
		DeviceName: "Quest Prober",
		DeviceType: protocol.DeviceTypeQuest,
	})
	for i := 0; i < 5; i++ {
		_, _ = probeSock.WriteToUDP(probeBytes, dst)
	}

	replies := 0
	buf := make([]byte, 4096)
	deadline := time.Now().Add(250 * time.Millisecond)
	for time.Now().Before(deadline) {
		_ = probeSock.SetReadDeadline(deadline)
		n, _, err := probeSock.ReadFromUDP(buf)
		if err != nil {
			break
		}
		if n > 0 {
			replies++
		}
	}
	if replies != 1 {
		t.Fatalf("expected exactly 1 rate-limited ANNOUNCE reply to 5 burst PROBEs, got %d", replies)
	}
}
