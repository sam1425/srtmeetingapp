package main

import (
	"bytes"
	"crypto/rand"
	"encoding/binary"
	"fmt"
	"log"
	"net"
	"sync"
	"sync/atomic"
	"time"
)

var punchMagic = []byte("SRTPUNCH")

type DirectUDPSession struct {
	peerID         string
	name           string
	obsPort        int
	obsAddr        *net.UDPAddr
	phoneAddr      *net.UDPAddr
	phoneLocalAddr *net.UDPAddr
	obs            *OBSController
	pool           *PortPool

	extConn *net.UDPConn
	obsConn *net.UDPConn
	closed  atomic.Bool
	punched atomic.Bool
	addrMu  sync.Mutex
}

func (pm *PeerManager) HandleDirectUDPOffer(peerID, name, remoteIP string, remotePort int, localIP string, localPort int) {
	pm.RemovePeer(peerID)
	pm.removeDirectPeer(peerID)

	phoneAddr, err := net.ResolveUDPAddr("udp4", fmt.Sprintf("%s:%d", remoteIP, remotePort))
	if err != nil {
		log.Printf("[DirectUDP:%s] invalid phone addr %s:%d: %v", name, remoteIP, remotePort, err)
		return
	}
	var phoneLocalAddr *net.UDPAddr
	if localIP != "" && localPort > 0 {
		phoneLocalAddr, _ = net.ResolveUDPAddr("udp4", fmt.Sprintf("%s:%d", localIP, localPort))
	}

	port, err := pm.pool.Acquire()
	if err != nil {
		log.Printf("[DirectUDP:%s] port pool exhausted: %v", name, err)
		return
	}
	obsAddr, _ := net.ResolveUDPAddr("udp4", fmt.Sprintf("127.0.0.1:%d", port))

	extConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4zero, Port: 0})
	if err != nil {
		pm.pool.Release(port)
		log.Printf("[DirectUDP:%s] failed to bind external UDP: %v", name, err)
		return
	}

	pubIP, pubPort, err := discoverPublicAddr(extConn)
	if err != nil {
		_ = extConn.Close()
		pm.pool.Release(port)
		log.Printf("[DirectUDP:%s] STUN failed: %v", name, err)
		return
	}

	obsConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		_ = extConn.Close()
		pm.pool.Release(port)
		log.Printf("[DirectUDP:%s] failed to bind local OBS UDP: %v", name, err)
		return
	}

	s := &DirectUDPSession{
		peerID:         peerID,
		name:           name,
		obsPort:        port,
		obsAddr:        obsAddr,
		phoneAddr:      phoneAddr,
		phoneLocalAddr: phoneLocalAddr,
		obs:            pm.obs,
		pool:           pm.pool,
		extConn:        extConn,
		obsConn:        obsConn,
	}

	pm.directMu.Lock()
	pm.directPeers[peerID] = s
	pm.directMu.Unlock()

	localHostIP := getOutboundLocalIP()
	localHostPort := extConn.LocalAddr().(*net.UDPAddr).Port

	s.obs.EnsureSource(name, port)
	log.Printf("[DirectUDP:%s] STUN=%s:%d LAN=%s:%d -> punching %s (LAN %v)",
		name, pubIP, pubPort, localHostIP, localHostPort, phoneAddr.String(), phoneLocalAddr)

	pm.sendSig(map[string]any{
		"type":      "udp_answer",
		"to":        peerID,
		"ip":        pubIP,
		"port":      pubPort,
		"localIp":   localHostIP,
		"localPort": localHostPort,
	})

	s.startLoops()
}

func (s *DirectUDPSession) getPhoneAddr() *net.UDPAddr {
	s.addrMu.Lock()
	defer s.addrMu.Unlock()
	return s.phoneAddr
}

func (s *DirectUDPSession) setPhoneAddr(addr *net.UDPAddr) {
	s.addrMu.Lock()
	s.phoneAddr = addr
	s.addrMu.Unlock()
}

func (s *DirectUDPSession) startLoops() {
	// Punch hole & keep NAT mapping alive (try both STUN and LAN)
	go func() {
		for i := 0; i < 40 && !s.closed.Load(); i++ {
			_, _ = s.extConn.WriteToUDP(punchMagic, s.getPhoneAddr())
			if s.phoneLocalAddr != nil && !s.punched.Load() {
				_, _ = s.extConn.WriteToUDP(punchMagic, s.phoneLocalAddr)
			}
			time.Sleep(100 * time.Millisecond)
		}
		ticker := time.NewTicker(5 * time.Second)
		defer ticker.Stop()
		for range ticker.C {
			if s.closed.Load() {
				return
			}
			_, _ = s.extConn.WriteToUDP(punchMagic, s.getPhoneAddr())
		}
	}()

	// Phone -> OBS
	go func() {
		buf := make([]byte, 2048)
		for !s.closed.Load() {
			n, from, err := s.extConn.ReadFromUDP(buf)
			if err != nil {
				return
			}
			if from != nil {
				s.setPhoneAddr(from)
			}
			if n == len(punchMagic) && bytes.Equal(buf[:n], punchMagic) {
				if s.punched.CompareAndSwap(false, true) {
					log.Printf("[DirectUDP:%s] P2P hole PUNCHED from %s!", s.name, from.String())
				}
				continue
			}
			_, _ = s.obsConn.WriteToUDP(buf[:n], s.obsAddr)
		}
	}()

	// OBS -> Phone
	go func() {
		buf := make([]byte, 2048)
		for !s.closed.Load() {
			n, _, err := s.obsConn.ReadFromUDP(buf)
			if err != nil {
				return
			}
			_, _ = s.extConn.WriteToUDP(buf[:n], s.getPhoneAddr())
		}
	}()
}

func getOutboundLocalIP() string {
	conn, err := net.Dial("udp4", "8.8.8.8:80")
	if err != nil {
		return ""
	}
	defer conn.Close()
	return conn.LocalAddr().(*net.UDPAddr).IP.String()
}

func (s *DirectUDPSession) Close() {
	if !s.closed.CompareAndSwap(false, true) {
		return
	}
	if s.extConn != nil {
		_ = s.extConn.Close()
	}
	if s.obsConn != nil {
		_ = s.obsConn.Close()
	}
	s.obs.RemoveSource(s.name, s.obsPort)
	s.pool.Release(s.obsPort)
	log.Printf("[DirectUDP:%s (%s)] session closed", s.name, s.peerID)
}

// discoverPublicAddr sends an RFC 5389 STUN Binding Request on conn and parses XOR-MAPPED-ADDRESS.
func discoverPublicAddr(conn *net.UDPConn) (string, int, error) {
	servers := []string{"stun.cloudflare.com:3478", "stun.l.google.com:19302"}
	var lastErr error

	for _, srv := range servers {
		raddr, err := net.ResolveUDPAddr("udp4", srv)
		if err != nil {
			lastErr = err
			continue
		}

		req := make([]byte, 20)
		binary.BigEndian.PutUint16(req[0:2], 0x0001)     // Binding Request
		binary.BigEndian.PutUint16(req[2:4], 0x0000)     // Length
		binary.BigEndian.PutUint32(req[4:8], 0x2112A442) // Magic Cookie
		_, _ = rand.Read(req[8:20])                      // Transaction ID

		for attempt := 0; attempt < 3; attempt++ {
			_, _ = conn.WriteToUDP(req, raddr)
			_ = conn.SetReadDeadline(time.Now().Add(1500 * time.Millisecond))
			resp := make([]byte, 1024)
			n, _, err := conn.ReadFromUDP(resp)
			_ = conn.SetReadDeadline(time.Time{})
			if err != nil {
				lastErr = err
				continue
			}
			if ip, port, ok := parseStunXorMapped(resp[:n], req[8:20]); ok {
				return ip, port, nil
			}
		}
	}
	if lastErr == nil {
		lastErr = fmt.Errorf("STUN timeout")
	}
	return "", 0, lastErr
}

func parseStunXorMapped(resp []byte, txID []byte) (string, int, bool) {
	if len(resp) < 20 || binary.BigEndian.Uint16(resp[0:2]) != 0x0101 {
		return "", 0, false
	}
	if !bytes.Equal(resp[8:20], txID) {
		return "", 0, false
	}
	msgLen := int(binary.BigEndian.Uint16(resp[2:4]))
	end := 20 + msgLen
	if end > len(resp) {
		end = len(resp)
	}
	offset := 20
	for offset+4 <= end {
		attrType := binary.BigEndian.Uint16(resp[offset : offset+2])
		attrLen := int(binary.BigEndian.Uint16(resp[offset+2 : offset+4]))
		valStart := offset + 4
		if valStart+attrLen > end {
			break
		}
		if attrType == 0x0020 && attrLen >= 8 && resp[valStart+1] == 0x01 { // XOR-MAPPED-ADDRESS IPv4
			xport := binary.BigEndian.Uint16(resp[valStart+2 : valStart+4])
			port := int(xport ^ 0x2112)
			ipBytes := make([]byte, 4)
			magic := []byte{0x21, 0x12, 0xA4, 0x42}
			for i := 0; i < 4; i++ {
				ipBytes[i] = resp[valStart+4+i] ^ magic[i]
			}
			return net.IP(ipBytes).String(), port, true
		}
		// Pad attribute length to 4-byte boundary
		padded := (attrLen + 3) &^ 3
		offset = valStart + padded
	}
	return "", 0, false
}

// Unused sync import guard if needed
var _ = sync.Mutex{}
