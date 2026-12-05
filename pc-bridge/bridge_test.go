package main

import (
	"encoding/binary"
	"encoding/json"
	"net"
	"testing"
)

func TestPortPool(t *testing.T) {
	pool := NewPortPool(10001, 10002)

	p1, err := pool.Acquire()
	if err != nil || p1 != 10001 {
		t.Fatalf("expected 10001, got %d (err=%v)", p1, err)
	}
	p2, err := pool.Acquire()
	if err != nil || p2 != 10002 {
		t.Fatalf("expected 10002, got %d (err=%v)", p2, err)
	}
	if _, err := pool.Acquire(); err == nil {
		t.Fatal("expected exhaustion error, got nil")
	}

	pool.Release(p1)
	p3, err := pool.Acquire()
	if err != nil || p3 != 10001 {
		t.Fatalf("expected 10001 after release, got %d (err=%v)", p3, err)
	}
}

func TestParseStunXorMapped(t *testing.T) {
	txID := []byte{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12}
	// Build a valid STUN Binding Success Response with XOR-MAPPED-ADDRESS (203.0.113.42:54321)
	resp := make([]byte, 32)
	binary.BigEndian.PutUint16(resp[0:2], 0x0101)     // Binding Success
	binary.BigEndian.PutUint16(resp[2:4], 12)         // Attr length
	binary.BigEndian.PutUint32(resp[4:8], 0x2112A442) // Magic cookie
	copy(resp[8:20], txID)

	binary.BigEndian.PutUint16(resp[20:22], 0x0020) // XOR-MAPPED-ADDRESS
	binary.BigEndian.PutUint16(resp[22:24], 8)
	resp[24] = 0x00
	resp[25] = 0x01 // IPv4
	binary.BigEndian.PutUint16(resp[26:28], 54321^0x2112)
	magic := []byte{0x21, 0x12, 0xA4, 0x42}
	ip := net.ParseIP("203.0.113.42").To4()
	for i := 0; i < 4; i++ {
		resp[28+i] = ip[i] ^ magic[i]
	}

	gotIP, gotPort, ok := parseStunXorMapped(resp, txID)
	if !ok || gotIP != "203.0.113.42" || gotPort != 54321 {
		t.Fatalf("got (%q, %d, %v), want (203.0.113.42, 54321, true)", gotIP, gotPort, ok)
	}

	// Wrong txID should fail
	badTx := make([]byte, 12)
	if _, _, ok := parseStunXorMapped(resp, badTx); ok {
		t.Fatal("expected failure for mismatched txID")
	}

	// Truncated should fail
	if _, _, ok := parseStunXorMapped(resp[:10], txID); ok {
		t.Fatal("expected failure for truncated packet")
	}
}

func TestParseICECandidate(t *testing.T) {
	raw := json.RawMessage(`{"candidate":"candidate:1 1 UDP 123 1.2.3.4 5000 typ host","sdpMid":"0","sdpMLineIndex":0}`)
	cand, ok := parseICECandidate(raw)
	if !ok || cand.Candidate == "" || cand.SDPMid == nil || *cand.SDPMid != "0" {
		t.Fatalf("unexpected parse result: %+v, ok=%v", cand, ok)
	}

	if _, ok := parseICECandidate(json.RawMessage(`{"candidate":""}`)); ok {
		t.Fatal("expected false for empty candidate")
	}
}

func TestDirectUDPSessionAllowedIP(t *testing.T) {
	s := &DirectUDPSession{
		initIP:         net.ParseIP("203.0.113.10"),
		phoneLocalAddr: &net.UDPAddr{IP: net.ParseIP("192.168.1.50"), Port: 5000},
	}
	if !s.isAllowedPeerIP(net.ParseIP("203.0.113.10")) {
		t.Fatal("expected initIP to be allowed")
	}
	if !s.isAllowedPeerIP(net.ParseIP("192.168.1.50")) {
		t.Fatal("expected LAN IP to be allowed")
	}
	if s.isAllowedPeerIP(net.ParseIP("198.51.100.99")) {
		t.Fatal("expected unknown IP to be rejected")
	}
}

func TestSignalingClientStopIdempotent(t *testing.T) {
	sc := NewSignalingClient("wss://example.com/ws", "room")
	sc.Stop()
	sc.Stop() // Must not panic
}
