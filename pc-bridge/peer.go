package main

import (
	"encoding/json"
	"fmt"
	"log"
	"net"
	"sync"
	"sync/atomic"

	"github.com/pion/webrtc/v4"
)

func defaultICEServers() []webrtc.ICEServer {
	return []webrtc.ICEServer{
		{URLs: []string{"stun:stun.cloudflare.com:3478"}},
		{URLs: []string{"stun:stun.l.google.com:19302", "stun:stun1.l.google.com:19302"}},
		{URLs: []string{"stun:stun.relay.metered.ca:80"}},
		{
			URLs: []string{
				"turn:global.relay.metered.ca:80",
				"turn:global.relay.metered.ca:80?transport=tcp",
				"turn:global.relay.metered.ca:443",
				"turns:global.relay.metered.ca:443?transport=tcp",
			},
			Username:       "fe959b436ebbd93082da7917",
			Credential:     "+bzKV1MtuU92HZST",
			CredentialType: webrtc.ICECredentialTypePassword,
		},
	}
}

type PortPool struct {
	mu   sync.Mutex
	used map[int]bool
	min  int
	max  int
}

func NewPortPool(minPort, maxPort int) *PortPool {
	return &PortPool{used: make(map[int]bool), min: minPort, max: maxPort}
}

func (p *PortPool) Acquire() (int, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	for port := p.min; port <= p.max; port++ {
		if !p.used[port] {
			p.used[port] = true
			return port, nil
		}
	}
	return 0, fmt.Errorf("no free ports in range %d-%d", p.min, p.max)
}

func (p *PortPool) Release(port int) {
	if port == 0 {
		return
	}
	p.mu.Lock()
	delete(p.used, port)
	p.mu.Unlock()
}

type PeerSession struct {
	peerID  string
	name    string
	obsPort int
	obsAddr *net.UDPAddr
	obs     *OBSController
	pool    *PortPool
	sendSig func(any)

	pc        *webrtc.PeerConnection
	mu        sync.Mutex
	remoteSet bool
	pending   []webrtc.ICECandidateInit
	closed    atomic.Bool

	udpConn *net.UDPConn
	dc      *webrtc.DataChannel
}

type PeerManager struct {
	obs     *OBSController
	pool    *PortPool
	sendSig func(any)

	mu    sync.Mutex
	peers map[string]*PeerSession

	directMu    sync.Mutex
	directPeers map[string]*DirectUDPSession
}

func NewPeerManager(obs *OBSController, sendSig func(any)) *PeerManager {
	return &PeerManager{
		obs:         obs,
		pool:        NewPortPool(10001, 10100),
		sendSig:     sendSig,
		peers:       make(map[string]*PeerSession),
		directPeers: make(map[string]*DirectUDPSession),
	}
}

func (pm *PeerManager) removeDirectPeer(peerID string) {
	pm.directMu.Lock()
	s := pm.directPeers[peerID]
	delete(pm.directPeers, peerID)
	pm.directMu.Unlock()
	if s != nil {
		s.Close()
	}
}

func (pm *PeerManager) HandleOffer(peerID, name, sdp string) {
	pm.mu.Lock()
	old := pm.peers[peerID]
	delete(pm.peers, peerID)
	pm.mu.Unlock()
	if old != nil {
		old.Close()
	}

	port, err := pm.pool.Acquire()
	if err != nil {
		log.Printf("[P2P:%s] port pool exhausted: %v", name, err)
		return
	}

	session, err := pm.newSession(peerID, name, port)
	if err != nil {
		pm.pool.Release(port)
		log.Printf("[P2P:%s] failed to create peer session: %v", name, err)
		return
	}

	pm.mu.Lock()
	pm.peers[peerID] = session
	pm.mu.Unlock()

	if err := session.handleOffer(sdp); err != nil {
		log.Printf("[P2P:%s] handleOffer error: %v", name, err)
		pm.RemovePeer(peerID)
	}
}

func (pm *PeerManager) HandleICE(peerID string, candidate webrtc.ICECandidateInit) {
	pm.mu.Lock()
	s := pm.peers[peerID]
	pm.mu.Unlock()
	if s != nil {
		s.addICE(candidate)
	}
}

func (pm *PeerManager) RemovePeer(peerID string) {
	pm.mu.Lock()
	s := pm.peers[peerID]
	delete(pm.peers, peerID)
	pm.mu.Unlock()
	if s != nil {
		s.Close()
	}
	pm.removeDirectPeer(peerID)
}

func (pm *PeerManager) CloseAll() {
	pm.mu.Lock()
	all := make([]*PeerSession, 0, len(pm.peers))
	for id, s := range pm.peers {
		all = append(all, s)
		delete(pm.peers, id)
	}
	pm.mu.Unlock()
	for _, s := range all {
		s.Close()
	}

	pm.directMu.Lock()
	allDirect := make([]*DirectUDPSession, 0, len(pm.directPeers))
	for id, s := range pm.directPeers {
		allDirect = append(allDirect, s)
		delete(pm.directPeers, id)
	}
	pm.directMu.Unlock()
	for _, s := range allDirect {
		s.Close()
	}
}

func (pm *PeerManager) newSession(peerID, name string, port int) (*PeerSession, error) {
	obsAddr, err := net.ResolveUDPAddr("udp", fmt.Sprintf("127.0.0.1:%d", port))
	if err != nil {
		return nil, err
	}

	pc, err := webrtc.NewPeerConnection(webrtc.Configuration{
		ICEServers: defaultICEServers(),
	})
	if err != nil {
		return nil, err
	}

	s := &PeerSession{
		peerID:  peerID,
		name:    name,
		obsPort: port,
		obsAddr: obsAddr,
		obs:     pm.obs,
		pool:    pm.pool,
		sendSig: pm.sendSig,
		pc:      pc,
	}

	pc.OnICECandidate(func(c *webrtc.ICECandidate) {
		if c == nil || s.closed.Load() {
			return
		}
		init := c.ToJSON()
		s.sendSig(map[string]any{
			"type":          "ice",
			"to":            s.peerID,
			"candidate":     init.Candidate,
			"sdpMid":        init.SDPMid,
			"sdpMLineIndex": init.SDPMLineIndex,
		})
	})

	pc.OnICEConnectionStateChange(func(state webrtc.ICEConnectionState) {
		log.Printf("[P2P:%s (%s)] ICE state -> %s", s.name, s.peerID, state.String())
		if state == webrtc.ICEConnectionStateFailed || state == webrtc.ICEConnectionStateClosed {
			pm.RemovePeer(s.peerID)
		}
	})

	pc.OnConnectionStateChange(func(state webrtc.PeerConnectionState) {
		if state != webrtc.PeerConnectionStateConnected {
			return
		}
		pair, err := pc.SCTP().Transport().ICETransport().GetSelectedCandidatePair()
		if err != nil || pair == nil {
			log.Printf("[P2P:%s] selected candidate pair unavailable: %v", s.name, err)
			return
		}
		relayed := pair.Local.Typ == webrtc.ICECandidateTypeRelay ||
			pair.Remote.Typ == webrtc.ICECandidateTypeRelay
		log.Printf("[P2P:%s] path: relayed=%v local=%s/%s remote=%s/%s",
			s.name, relayed,
			pair.Local.Typ, pair.Local.Protocol,
			pair.Remote.Typ, pair.Remote.Protocol)
	})

	pc.OnDataChannel(func(dc *webrtc.DataChannel) {
		log.Printf("[P2P:%s] DataChannel %q received", s.name, dc.Label())
		s.attachDataChannel(dc)
	})

	return s, nil
}

func (s *PeerSession) handleOffer(sdp string) error {
	if err := s.pc.SetRemoteDescription(webrtc.SessionDescription{
		Type: webrtc.SDPTypeOffer,
		SDP:  sdp,
	}); err != nil {
		return err
	}

	s.mu.Lock()
	s.remoteSet = true
	pending := s.pending
	s.pending = nil
	s.mu.Unlock()

	for _, c := range pending {
		if err := s.pc.AddICECandidate(c); err != nil {
			log.Printf("[P2P:%s] AddICECandidate (queued) error: %v", s.name, err)
		}
	}

	answer, err := s.pc.CreateAnswer(nil)
	if err != nil {
		return err
	}
	if err := s.pc.SetLocalDescription(answer); err != nil {
		return err
	}

	s.sendSig(map[string]any{
		"type": "answer",
		"to":   s.peerID,
		"sdp":  answer.SDP,
	})
	log.Printf("[P2P:%s] sent SDP answer", s.name)
	return nil
}

func (s *PeerSession) addICE(c webrtc.ICECandidateInit) {
	s.mu.Lock()
	if !s.remoteSet {
		s.pending = append(s.pending, c)
		s.mu.Unlock()
		return
	}
	s.mu.Unlock()

	if err := s.pc.AddICECandidate(c); err != nil {
		log.Printf("[P2P:%s] AddICECandidate error: %v", s.name, err)
	}
}

func (s *PeerSession) attachDataChannel(dc *webrtc.DataChannel) {
	s.mu.Lock()
	if s.udpConn != nil {
		_ = s.udpConn.Close()
		s.udpConn = nil
	}
	s.dc = dc
	s.mu.Unlock()

	dc.OnOpen(func() {
		// Unconnected ListenUDP avoids ECONNREFUSED before OBS binds the listener port
		conn, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
		if err != nil {
			log.Printf("[P2P:%s] failed to open local UDP socket: %v", s.name, err)
			return
		}
		s.mu.Lock()
		if s.closed.Load() {
			s.mu.Unlock()
			_ = conn.Close()
			return
		}
		s.udpConn = conn
		s.mu.Unlock()

		// Create/restart OBS ffmpeg_source in mode=listener on s.obsPort
		s.obs.EnsureSource(s.name, s.obsPort)
		log.Printf("[P2P:%s] tunnel OPEN (%s <-> OBS %s)", s.name, conn.LocalAddr(), s.obsAddr)

		// Read SRT responses from OBS -> send back to Android via DataChannel
		go func() {
			buf := make([]byte, 2048)
			for {
				n, _, err := conn.ReadFromUDP(buf)
				if err != nil {
					return
				}
				if s.closed.Load() {
					return
				}
				if err := dc.Send(buf[:n]); err != nil {
					return
				}
			}
		}()
	})

	dc.OnMessage(func(msg webrtc.DataChannelMessage) {
		s.mu.Lock()
		conn := s.udpConn
		s.mu.Unlock()
		if conn != nil {
			_, _ = conn.WriteToUDP(msg.Data, s.obsAddr)
		}
	})

	dc.OnClose(func() {
		log.Printf("[P2P:%s] DataChannel closed", s.name)
		s.mu.Lock()
		if s.udpConn != nil {
			_ = s.udpConn.Close()
			s.udpConn = nil
		}
		s.mu.Unlock()
	})
}

func (s *PeerSession) Close() {
	if !s.closed.CompareAndSwap(false, true) {
		return
	}
	s.mu.Lock()
	udpConn := s.udpConn
	s.udpConn = nil
	dc := s.dc
	s.dc = nil
	s.mu.Unlock()
	if udpConn != nil {
		_ = udpConn.Close()
	}
	if dc != nil {
		_ = dc.Close()
	}
	if s.pc != nil {
		_ = s.pc.Close()
	}
	s.obs.RemoveSource(s.name, s.obsPort)
	s.pool.Release(s.obsPort)
	log.Printf("[P2P:%s (%s)] session closed", s.name, s.peerID)
}

func parseICECandidate(raw json.RawMessage) (webrtc.ICECandidateInit, bool) {
	var msg struct {
		Candidate     string  `json:"candidate"`
		SDPMid        *string `json:"sdpMid"`
		SDPMLineIndex *uint16 `json:"sdpMLineIndex"`
	}
	if err := json.Unmarshal(raw, &msg); err != nil || msg.Candidate == "" {
		return webrtc.ICECandidateInit{}, false
	}
	return webrtc.ICECandidateInit{
		Candidate:     msg.Candidate,
		SDPMid:        msg.SDPMid,
		SDPMLineIndex: msg.SDPMLineIndex,
	}, true
}
