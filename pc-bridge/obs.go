package main

import (
	"fmt"
	"log"
	"sync"
	"time"

	"github.com/andreykaipov/goobs"
	"github.com/andreykaipov/goobs/api/requests/inputs"
	"github.com/andreykaipov/goobs/api/requests/mediainputs"
	"github.com/andreykaipov/goobs/api/requests/scenes"
)

type OBSController struct {
	addr       string
	password   string
	sceneName  string
	latencyMs  int
	staticMode bool

	mu         sync.Mutex
	rpcMu      sync.Mutex
	client     *goobs.Client
	sourcePort map[string]int
	stopCh     chan struct{}
}

func NewOBSController(addr, password, sceneName string, latencyMs int, staticMode bool) *OBSController {
	return &OBSController{
		addr:       addr,
		password:   password,
		sceneName:  sceneName,
		latencyMs:  latencyMs,
		staticMode: staticMode,
		sourcePort: make(map[string]int),
		stopCh:     make(chan struct{}),
	}
}

func (o *OBSController) Start() {
	go o.connectLoop()
}

func (o *OBSController) Stop() {
	close(o.stopCh)
	o.mu.Lock()
	defer o.mu.Unlock()
	if o.client != nil {
		_ = o.client.Disconnect()
		o.client = nil
	}
}

func (o *OBSController) connectLoop() {
	for {
		select {
		case <-o.stopCh:
			return
		default:
		}

		o.mu.Lock()
		connected := o.client != nil
		o.mu.Unlock()

		if !connected {
			var opts []goobs.Option
			if o.password != "" {
				opts = append(opts, goobs.WithPassword(o.password))
			}
			c, err := goobs.New(o.addr, opts...)
			if err != nil {
				log.Printf("[OBS] waiting for OBS WebSocket (%s): %v", o.addr, err)
			} else {
				log.Printf("[OBS] connected to OBS WebSocket at %s", o.addr)
				o.mu.Lock()
				o.client = c
				o.mu.Unlock()
				o.ensureScene()
			}
		}

		select {
		case <-o.stopCh:
			return
		case <-time.After(3 * time.Second):
		}
	}
}

func (o *OBSController) getClient() *goobs.Client {
	o.mu.Lock()
	defer o.mu.Unlock()
	return o.client
}

func (o *OBSController) markDisconnected(c *goobs.Client) {
	o.mu.Lock()
	defer o.mu.Unlock()
	if o.client == c {
		_ = o.client.Disconnect()
		o.client = nil
	}
}

func (o *OBSController) ensureScene() {
	c := o.getClient()
	if c == nil {
		return
	}
	_, err := c.Scenes.CreateScene(&scenes.CreateSceneParams{SceneName: &o.sceneName})
	if err != nil {
		return
	}
	log.Printf("[OBS] created scene %q", o.sceneName)
}

func (o *OBSController) EnsureSource(name string, port int) {
	o.rpcMu.Lock()
	defer o.rpcMu.Unlock()

	o.mu.Lock()
	o.sourcePort[name] = port
	o.mu.Unlock()

	c := o.getClient()
	if c == nil {
		log.Printf("[OBS] not connected yet; cannot create source %q", name)
		return
	}
	o.ensureScene()

	inputName := "SRT - " + name
	inputKind := "ffmpeg_source"
	srtURL := fmt.Sprintf("srt://127.0.0.1:%d?mode=listener&latency=%d", port, o.latencyMs*1000)

	settings := map[string]any{
		"is_local_file":       false,
		"input":               srtURL,
		"hw_decode":           true,
		"clear_on_media_end":  false,
		"restart_on_activate": false,
		"buffering_mb":        0,
		"reconnect_delay_sec": 1,
	}

	enabled := true
	_, err := c.Inputs.CreateInput(&inputs.CreateInputParams{
		SceneName:        &o.sceneName,
		InputName:        &inputName,
		InputKind:        &inputKind,
		InputSettings:    settings,
		SceneItemEnabled: &enabled,
	})
	if err != nil {
		overlay := true
		_, setErr := c.Inputs.SetInputSettings(&inputs.SetInputSettingsParams{
			InputName:     &inputName,
			InputSettings: settings,
			Overlay:       &overlay,
		})
		if setErr != nil {
			log.Printf("[OBS] failed to create/update input %q: %v / %v", inputName, err, setErr)
			o.markDisconnected(c)
			return
		}
		restartAction := "OBS_WEBSOCKET_MEDIA_INPUT_ACTION_RESTART"
		_, _ = c.MediaInputs.TriggerMediaInputAction(&mediainputs.TriggerMediaInputActionParams{
			InputName:   &inputName,
			MediaAction: &restartAction,
		})
		log.Printf("[OBS] refreshed source %q -> %s", inputName, srtURL)
		return
	}

	log.Printf("[OBS] added source %q -> %s", inputName, srtURL)
}

func (o *OBSController) RemoveSource(name string, port int) {
	o.rpcMu.Lock()
	defer o.rpcMu.Unlock()

	o.mu.Lock()
	if cur, ok := o.sourcePort[name]; ok && cur != port {
		o.mu.Unlock()
		return
	}
	delete(o.sourcePort, name)
	o.mu.Unlock()

	if o.staticMode {
		return
	}
	c := o.getClient()
	if c == nil {
		return
	}
	inputName := "SRT - " + name
	_, err := c.Inputs.RemoveInput(&inputs.RemoveInputParams{
		InputName: &inputName,
	})
	if err != nil {
		return
	}
	log.Printf("[OBS] removed source %q", inputName)
}
