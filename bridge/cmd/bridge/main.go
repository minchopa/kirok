// Command kirok-bridge is the Kirok subscription-AI summary bridge.
//
//	kirok-bridge serve   run the HTTP API (default 127.0.0.1:8787, behind `tailscale serve`)
//	kirok-bridge pair    create/rotate the Bearer token and print a pairing QR
//	kirok-bridge health  check the local agy / claude / codex CLIs
//	kirok-bridge backup  status|prune|purge the phone backup store
//	kirok-bridge web     print a one-time address to log in to the web viewer
//	kirok-bridge after-summary  choose the tool that gets each new summary
package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/ask"
	"github.com/Stopthinkingman/kirok/bridge/internal/config"
	"github.com/Stopthinkingman/kirok/bridge/internal/jobs"
	"github.com/Stopthinkingman/kirok/bridge/internal/pair"
	"github.com/Stopthinkingman/kirok/bridge/internal/provider"
	"github.com/Stopthinkingman/kirok/bridge/internal/server"
)

const usage = `usage: kirok-bridge <command> [flags]

commands:
  serve    run the summary HTTP API
  pair     create a pairing token and print the QR code / JSON payload
  health   check installed provider CLIs (agy, claude, codex)
  backup   status | prune | purge --device <id> | purge --all
  web      print a one-time address to log in to the web viewer
  after-summary   show | set <tool> | test: what happens after each summary

Run "kirok-bridge <command> -h" for command flags.
`

var Version = "0.10.1"

func main() {
	if Version != "" {
		server.Version = Version
	}
	if len(os.Args) < 2 {
		fmt.Fprint(os.Stderr, usage)
		os.Exit(2)
	}
	var err error
	switch os.Args[1] {
	case "--version":
		fmt.Println(server.Version)
		return
	case "serve":
		err = cmdServe(os.Args[2:])
	case "pair":
		err = cmdPair(os.Args[2:])
	case "health":
		err = cmdHealth(os.Args[2:])
	case "backup":
		err = cmdBackup(os.Args[2:])
	case "web":
		err = cmdWeb(os.Args[2:])
	case "after-summary":
		err = cmdAfterSummary(os.Args[2:])
	case "-h", "--help", "help":
		fmt.Print(usage)
		return
	default:
		fmt.Fprintf(os.Stderr, "unknown command %q\n\n%s", os.Args[1], usage)
		os.Exit(2)
	}
	if err != nil {
		fmt.Fprintln(os.Stderr, "error:", err)
		os.Exit(1)
	}
}

func configFlag(fs *flag.FlagSet) *string {
	def, _ := config.DefaultPath()
	return fs.String("config", def, "config file path")
}

func cmdServe(args []string) error {
	fs := flag.NewFlagSet("serve", flag.ExitOnError)
	cfgPath := configFlag(fs)
	listen := fs.String("listen", "", "listen address (overrides config; default 127.0.0.1:8787)")
	fs.Parse(args)

	cfg, err := config.Load(*cfgPath)
	if err != nil {
		return err
	}
	if *listen != "" {
		cfg.Listen = *listen
	}
	if cfg.Token == "" {
		return fmt.Errorf("no token in %s: run `kirok-bridge pair` first", *cfgPath)
	}

	factory := func(name string) provider.Provider {
		return provider.New(name, cfg.Providers[name])
	}
	m := jobs.New(factory, cfg.QueueSize, cfg.Timeout(), 24*time.Hour)
	m.SetHourlyLimit(cfg.Summary.MaxJobsPerHour)
	asker := ask.New(factory, cfg.AskTimeout())
	if cfg.AskOverallSec > 0 {
		asker.Overall = time.Duration(cfg.AskOverallSec) * time.Second
	}

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	// Startup CLI self-check (version + login, via the CLIs' own status commands only).
	checkCtx, checkCancel := context.WithTimeout(ctx, 20*time.Second)
	health := provider.Check(checkCtx, cfg)
	checkCancel()
	provider.UpdateHealth(health)
	for _, hp := range health {
		if hp.Unconfirmed {
			log.Printf("provider %s: %s", hp.Name, hp.Error)
		} else if hp.Error != "" {
			log.Printf("provider %s unavailable: %s", hp.Name, hp.Error)
		} else {
			log.Printf("provider %s ready (%s)", hp.Name, hp.Version)
		}
	}
	workerDone := make(chan struct{})
	go func() { defer close(workerDone); m.Run(ctx) }()

	api := server.New(cfg, m, asker, nil)
	defer api.Close()
	api.SeedHealth(health)
	api.AllowProviderOrder(*cfgPath)
	go api.TidyTrash(ctx)
	srv := &http.Server{
		// Requests inherit the signal context so an in-flight /v1/ask is
		// cancelled (and its CLI cleaned up) on shutdown.
		BaseContext:       func(net.Listener) context.Context { return ctx },
		Addr:              cfg.Listen,
		Handler:           api.Handler(),
		ReadHeaderTimeout: 10 * time.Second,
		ReadTimeout:       60 * time.Second,
		WriteTimeout:      60 * time.Second,
		IdleTimeout:       120 * time.Second,
		MaxHeaderBytes:    64 << 10,
	}
	errc := make(chan error, 1)
	go func() { errc <- srv.ListenAndServe() }()
	log.Printf("kirok-bridge %s listening on http://%s (fallback order %v, timeout %s, ask timeout %s)", server.Version, cfg.Listen, cfg.FallbackOrder, cfg.Timeout(), cfg.AskTimeout())

	select {
	case err := <-errc:
		if !errors.Is(err, http.ErrServerClosed) {
			return err
		}
	case <-ctx.Done():
		log.Print("shutting down")
		sctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		_ = srv.Shutdown(sctx)
		// Let the in-flight job unwind so provider cleanup (e.g. agy
		// conversation deletion, which uses its own short background
		// deadline) finishes before the process exits.
		select {
		case <-workerDone:
		case <-time.After(30 * time.Second):
			log.Print("WARNING: job worker did not stop within 30s")
		}
		// Same for an in-flight question (agy conversation deletion).
		if !asker.Drain(30 * time.Second) {
			log.Print("WARNING: ask did not stop within 30s")
		}
	}
	return nil
}

func cmdPair(args []string) error {
	fs := flag.NewFlagSet("pair", flag.ExitOnError)
	cfgPath := configFlag(fs)
	urlOverride := fs.String("url", "", "bridge base URL for the app (default: detect https://<tailscale MagicDNS name>)")
	rotate := fs.Bool("rotate", false, "generate a new token even if one exists (invalidates paired phones)")
	jsonOnly := fs.Bool("json", false, "print only the JSON payload")
	allowInsecure := fs.Bool("allow-insecure-http", false, "accept a plain http:// --url (development/testing only; the app requires https)")
	fs.Parse(args)

	cfg, err := config.Load(*cfgPath)
	if err != nil {
		return err
	}
	if cfg.Token == "" || *rotate {
		tok, err := pair.NewToken()
		if err != nil {
			return err
		}
		cfg.Token = tok
	}

	baseURL := *urlOverride
	if baseURL == "" {
		baseURL, err = pair.DetectTailscaleURL(context.Background())
		if err != nil {
			if cfg.PublicURL == "" {
				return fmt.Errorf("%v\npass the app-facing URL explicitly: kirok-bridge pair --url https://<host>", err)
			}
			fmt.Fprintf(os.Stderr, "warning: %v; using saved public_url\n", err)
			baseURL = cfg.PublicURL
		}
	}
	if err := pair.ValidateURL(baseURL, *allowInsecure); err != nil {
		return fmt.Errorf("--url %q: %w", baseURL, err)
	}
	cfg.PublicURL = baseURL
	if err := config.Save(*cfgPath, cfg); err != nil {
		return err
	}

	payload, err := json.Marshal(pair.NewPayload(baseURL, cfg.Token))
	if err != nil {
		return err
	}
	if *jsonOnly {
		fmt.Println(string(payload))
		return nil
	}
	qrText, err := pair.RenderQR(string(payload))
	if err != nil {
		return err
	}
	fmt.Printf("Scan this QR code in the app (설정 → PC 브리지 연결):\n\n%s\n", qrText)
	fmt.Printf("URL:     %s\nConfig:  %s (0600)\nPayload: %s\n\n", baseURL, *cfgPath, payload)
	fmt.Println("The payload contains the secret token. Do not share it.")
	fmt.Println("Expose the bridge on the tailnet with:  tailscale serve --bg 8787")
	fmt.Println("Restart `kirok-bridge serve` after rotating the token.")
	return nil
}

func cmdHealth(args []string) error {
	fs := flag.NewFlagSet("health", flag.ExitOnError)
	cfgPath := configFlag(fs)
	asJSON := fs.Bool("json", false, "print JSON")
	fs.Parse(args)

	cfg, err := config.Load(*cfgPath)
	if err != nil {
		return err
	}
	st := provider.Check(context.Background(), cfg)
	if *asJSON {
		enc := json.NewEncoder(os.Stdout)
		enc.SetIndent("", "  ")
		return enc.Encode(st)
	}
	fmt.Printf("config: %s (token %s)\n", *cfgPath, map[bool]string{true: "set", false: "NOT SET — run `kirok-bridge pair`"}[cfg.Token != ""])
	fmt.Printf("fallback order: %v\n\n", cfg.FallbackOrder)
	ok := 0
	for _, s := range st {
		mark := "✗"
		if s.Installed && s.Error == "" {
			mark = "✓"
			ok++
		}
		fmt.Printf("%s %-7s installed=%-5v enabled=%-5v version=%q path=%s model=%s\n", mark, s.Name, s.Installed, s.Enabled, s.Version, s.BinaryPath, s.Model)
		if s.Error != "" {
			fmt.Printf("    error: %s\n", s.Error)
		}
	}
	if ok == 0 {
		return errors.New("no provider CLI is usable")
	}
	return nil
}
