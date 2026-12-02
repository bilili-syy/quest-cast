package main

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"flag"
	"fmt"
	"log"
	"net/http"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"questcast-desktop/internal/buildinfo"
	"questcast-desktop/internal/diag"
	"questcast-desktop/internal/discovery"
	"questcast-desktop/internal/files"
	"questcast-desktop/internal/handoff"
	"questcast-desktop/internal/input"
	"questcast-desktop/internal/pairing"
	"questcast-desktop/internal/protocol"
	"questcast-desktop/internal/server"
	"questcast-desktop/internal/settings"
	"questcast-desktop/internal/syswin"
	"questcast-desktop/web"
)

func main() {
	defaultName, err := os.Hostname()
	if err != nil || strings.TrimSpace(defaultName) == "" {
		defaultName = "QuestLinkCast-PC"
	}

	port := flag.Int("port", protocol.DefaultHTTPPort, "HTTP & WebSocket server port")
	discoveryPort := flag.Int("discovery-port", protocol.DefaultDiscoveryPort, "UDP LAN discovery port")
	deviceName := flag.String("name", "", "Visible device name on the LAN (overrides persisted setting)")
	allowControl := flag.Bool("allow-control", false, "Allow remote mouse/keyboard control of this PC on startup")
	autoApprovePairing := flag.Bool("auto-approve-pairing", false, "Automatically approve valid PIN pairing requests without local dashboard confirmation")
	noOpen := flag.Bool("no-open", false, "Do not automatically open the Web Console in the default browser")
	noTray := flag.Bool("no-tray", false, "Disable Windows system tray icon")
	downloadsDir := flag.String("downloads-dir", "", "Directory for received LAN files and APKs (default: ~/Downloads/QuestLinkCast-Downloads)")
	configDir := flag.String("config-dir", "", "Directory for persisted settings.json and trusted_devices.json")
	updateURL := flag.String("update-url", "", "Override update manifest version.json URL")
	flag.Parse()

	localURL := fmt.Sprintf("http://127.0.0.1:%d", *port)

	// Single-instance check (Windows named mutex). If another instance is already running, open its console and exit.
	instanceLock, alreadyRunning, instErr := syswin.AcquireSingleInstance(syswin.DefaultSingleInstanceMutex)
	if instErr != nil {
		log.Printf("[WARN] single-instance lock unavailable (%v); continuing", instErr)
	} else if alreadyRunning {
		fmt.Printf("QuestLinkCast Desktop is already running. Opening %s...\n", localURL)
		if !*noOpen {
			_ = handoff.DefaultURLOpener(localURL)
		}
		return
	}
	if instanceLock != nil {
		defer func() { _ = instanceLock.Release() }()
	}

	diagLogger := diag.NewLogger(diag.DefaultCapacity)
	diagLogger.SetMirror(log.Printf)

	settingsStore, err := settings.NewStore(*configDir, defaultName)
	if err != nil {
		log.Fatalf("Failed to initialize settings store: %v", err)
	}
	saved := settingsStore.Get()

	effectiveName := strings.TrimSpace(*deviceName)
	if effectiveName == "" {
		effectiveName = saved.DeviceName
	}
	if effectiveName == "" {
		effectiveName = defaultName
	}

	effectiveUpdateURL := strings.TrimSpace(*updateURL)
	if effectiveUpdateURL == "" {
		effectiveUpdateURL = saved.UpdateManifestURL
	}

	deviceID := strings.TrimSpace(saved.DeviceID)
	if deviceID == "" {
		deviceID = makeDeviceID(effectiveName)
		_, _ = settingsStore.Update(func(cur *settings.Settings) {
			cur.DeviceID = deviceID
		})
	}
	pairingMgr := pairing.NewManager(pairing.DefaultPINTTL, pairing.DefaultSessionTTL)
	pairingMgr.SetRequireApproval(!*autoApprovePairing)
	if err := pairingMgr.EnableTrustedPersistence(settingsStore.ConfigDir()); err != nil {
		diagLogger.Logf("[WARN] trusted device persistence unavailable: %v", err)
	}

	inputCtrl := input.NewController(nil)
	inputCtrl.SetEnabled(*allowControl)
	handoffMgr := handoff.NewManager(nil, nil)

	effectiveDownloadsDir := strings.TrimSpace(*downloadsDir)
	if effectiveDownloadsDir == "" {
		effectiveDownloadsDir = strings.TrimSpace(saved.DownloadsDir)
	}
	fileStore, err := files.NewStore(effectiveDownloadsDir, files.DefaultMaxFileBytes)
	if err != nil {
		log.Fatalf("Failed to initialize file transfer store: %v", err)
	}
	abrCtrl := protocol.NewAdaptiveBitrateController(protocol.ABRDefaultBitrateKbps)

	exePath, _ := os.Executable()
	ctx, stopSignals := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stopSignals()
	runCtx, cancelRun := context.WithCancel(ctx)
	defer cancelRun()

	var tray *syswin.Tray
	trayActive := false
	if !*noTray {
		tr, tErr := syswin.StartTray("星链投屏", func() {
			_ = handoff.DefaultURLOpener(localURL)
		}, func() {
			cancelRun()
		})
		if tErr != nil {
			diagLogger.Logf("[WARN] system tray unavailable: %v", tErr)
		} else if tr != nil {
			tray = tr
			trayActive = tr.Active()
			defer tray.Stop()
		}
	}

	var srv *server.Server
	disc := discovery.NewEngine(discovery.Config{
		Port: *discoveryPort,
		SelfInfo: func() protocol.DiscoveryPacket {
			if srv != nil {
				return srv.SelfDiscoveryPacket()
			}
			return protocol.DiscoveryPacket{
				DeviceID:   deviceID,
				DeviceName: effectiveName,
				DeviceType: protocol.DeviceTypePC,
				HTTPPort:   *port,
			}
		},
		Logf: diagLogger.Logf,
	})

	srv = server.New(server.Config{
		DeviceID:          deviceID,
		DeviceName:        effectiveName,
		HTTPPort:          *port,
		DiscoveryPort:     *discoveryPort,
		Pairing:           pairingMgr,
		Discovery:         disc,
		Input:             inputCtrl,
		Handoff:           handoffMgr,
		Files:             fileStore,
		ABR:               abrCtrl,
		Settings:          settingsStore,
		DiagLogger:        diagLogger,
		UpdateManifestURL: effectiveUpdateURL,
		TrayActive:        trayActive,
		SingleInstance:    instanceLock != nil,
		ExecutablePath:    exePath,
		OnAutoStartChange: func(enabled bool) error {
			return syswin.SetAutoStart(enabled, exePath)
		},
		NotifyFunc: func(title, message string) {
			if tray != nil {
				tray.Notify(title, message)
			}
		},
		WebFS: web.Assets,
		Logf:  diagLogger.Logf,
	})

	if err := disc.Start(runCtx); err != nil {
		diagLogger.Logf("[WARN] UDP discovery port %d unavailable (%v); continuing without LAN broadcast", *discoveryPort, err)
	}

	// Non-blocking background update check if manifest URL is configured.
	srv.StartBackgroundUpdateCheck(runCtx)

	lanIP := discovery.LocalLANIP()
	pin, _ := pairingMgr.CurrentPIN()
	lanURL := fmt.Sprintf("http://%s:%d", lanIP, *port)

	printDashboard(effectiveName, deviceID, lanURL, localURL, *discoveryPort, pin, inputCtrl.Enabled(), pairingMgr.ApprovalRequired(), fileStore.Dir())
	diagLogger.Logf("QuestLinkCast Desktop v%s (build %s, commit %s) started on %s (downloadsDir=%q, autoReconnect=%v)",
		buildinfo.Version, buildinfo.BuildNumber, buildinfo.Commit, lanURL, fileStore.Dir(), saved.AutoReconnect)

	errCh := make(chan error, 1)
	go func() {
		if err := srv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
			errCh <- err
		}
		close(errCh)
	}()

	if !*noOpen {
		go func() {
			time.Sleep(350 * time.Millisecond)
			_ = handoff.DefaultURLOpener(localURL)
		}()
	}

	select {
	case <-runCtx.Done():
		fmt.Println("\nShutting down QuestLinkCast Desktop Agent...")
	case err := <-errCh:
		if err != nil {
			log.Fatalf("HTTP server error: %v", err)
		}
	}

	shutdownCtx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
	defer cancel()
	_ = srv.Shutdown(shutdownCtx)
	_ = disc.Stop()
	fmt.Println("Stopped cleanly.")
}

func makeDeviceID(name string) string {
	b := make([]byte, 4)
	_, _ = rand.Read(b)
	clean := strings.ToLower(strings.Map(func(r rune) rune {
		if (r >= 'a' && r <= 'z') || (r >= '0' && r <= '9') {
			return r
		}
		if r >= 'A' && r <= 'Z' {
			return r + ('a' - 'A')
		}
		return '-'
	}, name))
	clean = strings.Trim(clean, "-")
	if len(clean) > 16 {
		clean = clean[:16]
	}
	if clean == "" {
		clean = "pc"
	}
	return fmt.Sprintf("pc-%s-%s", clean, hex.EncodeToString(b))
}

func printDashboard(name, id, lanURL, localURL string, discPort int, pin string, controlEnabled, requireApproval bool, downloadsDir string) {
	ctrlText := "DISABLED (toggle at local console or --allow-control)"
	if controlEnabled {
		ctrlText = "ENABLED  (paired peers can control mouse & keyboard)"
	}
	approvalText := "REQUIRED (confirm incoming peers on local console)"
	if !requireApproval {
		approvalText = "AUTO-APPROVE (--auto-approve-pairing enabled)"
	}
	fmt.Println("================================================================")
	fmt.Printf("  QuestLinkCast Desktop Agent v%s (Build %s)\n", buildinfo.Version, buildinfo.BuildNumber)
	fmt.Println("================================================================")
	fmt.Printf("  Device Name   : %s (%s)\n", name, id)
	fmt.Printf("  LAN Console   : %s\n", lanURL)
	fmt.Printf("  Local Admin   : %s\n", localURL)
	fmt.Printf("  UDP Discovery : 0.0.0.0:%d (LAN broadcast)\n", discPort)
	fmt.Printf("  Pairing PIN   : %s (one-time; rotates after pairing or 5 failures)\n", pin)
	fmt.Printf("  Pair Approval : %s\n", approvalText)
	fmt.Printf("  Remote Control: %s\n", ctrlText)
	fmt.Printf("  Downloads Dir : %s\n", downloadsDir)
	fmt.Println("================================================================")
	fmt.Println("  Press Ctrl+C to stop.")
}
