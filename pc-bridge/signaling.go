package main

import (
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net/url"
	"sync"
	"time"

	"github.com/gorilla/websocket"
)

type SignalingClient struct {
	wsURL  string
	room   string
	pm       *PeerManager
	stopCh   chan struct{}
	stopOnce sync.Once

	mu   sync.Mutex
	conn *websocket.Conn
}

func NewSignalingClient(wsURL, room string) *SignalingClient {
	return &SignalingClient{
		wsURL:  wsURL,
		room:   room,
		stopCh: make(chan struct{}),
	}
}

func (sc *SignalingClient) SetPeerManager(pm *PeerManager) {
	sc.pm = pm
}

func (sc *SignalingClient) Send(v any) {
	data, err := json.Marshal(v)
	if err != nil {
		return
	}
	sc.mu.Lock()
	c := sc.conn
	if c != nil {
		_ = c.SetWriteDeadline(time.Now().Add(5 * time.Second))
		if err := c.WriteMessage(websocket.TextMessage, data); err != nil {
			log.Printf("[Signal] write error: %v", err)
		}
	}
	sc.mu.Unlock()
}

func (sc *SignalingClient) Run() {
	backoff := 1 * time.Second
	for {
		select {
		case <-sc.stopCh:
			return
		default:
		}

		err := sc.connectAndServe()
		if err != nil {
			log.Printf("[Signal] disconnected: %v (retrying in %s)", err, backoff)
		}

		select {
		case <-sc.stopCh:
			return
		case <-time.After(backoff):
		}
		if backoff < 10*time.Second {
			backoff *= 2
		}
	}
}

func (sc *SignalingClient) Stop() {
	sc.stopOnce.Do(func() {
		close(sc.stopCh)
	})
	sc.mu.Lock()
	if sc.conn != nil {
		_ = sc.conn.Close()
		sc.conn = nil
	}
	sc.mu.Unlock()
}

func (sc *SignalingClient) connectAndServe() error {
	u, err := url.Parse(sc.wsURL)
	if err != nil {
		return err
	}
	q := u.Query()
	q.Set("room", sc.room)
	q.Set("role", "host")
	q.Set("peerId", "obs-host")
	q.Set("name", "OBS")
	u.RawQuery = q.Encode()

	conn, resp, err := websocket.DefaultDialer.Dial(u.String(), nil)
	if err != nil {
		if resp != nil {
			body, _ := io.ReadAll(io.LimitReader(resp.Body, 512))
			_ = resp.Body.Close()
			return fmt.Errorf("%w (HTTP %s: %s)", err, resp.Status, string(body))
		}
		return err
	}

	sc.mu.Lock()
	sc.conn = conn
	sc.mu.Unlock()
	log.Printf("[Signal] connected to room %q (%s)", sc.room, u.String())

	pingStop := make(chan struct{})
	go func() {
		ticker := time.NewTicker(20 * time.Second)
		defer ticker.Stop()
		for {
			select {
			case <-pingStop:
				return
			case <-sc.stopCh:
				return
			case <-ticker.C:
				sc.Send(map[string]string{"type": "ping"})
			}
		}
	}()

	defer func() {
		close(pingStop)
		sc.mu.Lock()
		if sc.conn == conn {
			sc.conn = nil
		}
		sc.mu.Unlock()
		_ = conn.Close()
	}()

	for {
		_, raw, err := conn.ReadMessage()
		if err != nil {
			return err
		}

		var env struct {
			Type      string `json:"type"`
			From      string `json:"from"`
			Name      string `json:"name"`
			SDP       string `json:"sdp"`
			Peer      string `json:"peerId"`
			IP        string `json:"ip"`
			Port      int    `json:"port"`
			LocalIP   string `json:"localIp"`
			LocalPort int    `json:"localPort"`
		}
		if err := json.Unmarshal(raw, &env); err != nil {
			continue
		}

		switch env.Type {
		case "pong", "peers", "peer_joined":
			// informational
		case "udp_offer":
			if sc.pm != nil && env.From != "" && env.IP != "" && env.Port > 0 {
				name := env.Name
				if name == "" {
					name = env.From
				}
				go sc.pm.HandleDirectUDPOffer(env.From, name, env.IP, env.Port, env.LocalIP, env.LocalPort)
			}
		case "offer":
			if sc.pm != nil && env.From != "" && env.SDP != "" {
				name := env.Name
				if name == "" {
					name = env.From
				}
				sc.pm.HandleOffer(env.From, name, env.SDP)
			}
		case "ice":
			if sc.pm != nil && env.From != "" {
				if cand, ok := parseICECandidate(raw); ok {
					sc.pm.HandleICE(env.From, cand)
				}
			}
		case "peer_left":
			if sc.pm != nil && env.Peer != "" {
				sc.pm.RemovePeer(env.Peer)
			}
		}
	}
}
