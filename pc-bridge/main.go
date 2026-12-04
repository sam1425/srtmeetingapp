package main

import (
	"flag"
	"log"
	"os"
	"os/signal"
	"syscall"
)

func envOr(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func main() {
	signalURL := flag.String("signal", envOr("SIGNALING_URL", "wss://srt-meeting.sadasipa.workers.dev/ws"), "WebSocket signaling URL")
	room := flag.String("room", envOr("MEETING_ROOM", "meeting"), "Meeting room code")
	obsWS := flag.String("obs-ws", "127.0.0.1:4455", "OBS WebSocket host:port")
	obsPass := flag.String("obs-password", os.Getenv("OBS_WS_PASSWORD"), "OBS WebSocket password")
	scene := flag.String("scene", envOr("OBS_SCENE", "Meeting"), "Target OBS scene name")
	latency := flag.Int("latency", 120, "Default SRT latency in ms for OBS ffmpeg_source")
	staticMode := flag.Bool("static", false, "Keep OBS sources when participants disconnect")
	flag.Parse()

	log.Printf("Starting SRT Meeting PC Bridge (room=%q, signal=%s, obs=%s)",
		*room, *signalURL, *obsWS)

	obs := NewOBSController(*obsWS, *obsPass, *scene, *latency, *staticMode)
	obs.Start()
	defer obs.Stop()

	sigClient := NewSignalingClient(*signalURL, *room)
	pm := NewPeerManager(obs, sigClient.Send)
	sigClient.SetPeerManager(pm)

	go sigClient.Run()

	stop := make(chan os.Signal, 1)
	signal.Notify(stop, syscall.SIGINT, syscall.SIGTERM)
	<-stop

	log.Println("Shutting down...")
	sigClient.Stop()
	pm.CloseAll()
}
