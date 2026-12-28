package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"time"

	"github.com/Stopthinkingman/kirok/bridge/internal/config"
)

// cmdWeb asks the running bridge for a login address. It never opens a browser.
func cmdWeb(args []string) error {
	return runWeb(args, os.Stdout)
}

func runWeb(args []string, out io.Writer) error {
	fs := flag.NewFlagSet("web", flag.ContinueOnError)
	fs.SetOutput(out)
	cfgPath := configFlag(fs)
	listen := fs.String("listen", "", "address of the running bridge, if serve was started with --listen")
	if err := fs.Parse(args); err != nil {
		if errors.Is(err, flag.ErrHelp) {
			return nil
		}
		return err
	}
	cfg, err := config.Load(*cfgPath)
	if err != nil {
		return err
	}
	if cfg.Token == "" {
		return errors.New("아직 폰과 연결하지 않았습니다. 먼저 kirok-bridge pair를 실행하세요")
	}
	if *listen != "" {
		cfg.Listen = *listen
	}
	host, port, err := net.SplitHostPort(cfg.Listen)
	if err != nil {
		return errors.New("listen 주소를 읽을 수 없습니다")
	}
	if ip := net.ParseIP(host); host == "" || ip.IsUnspecified() {
		host = "127.0.0.1"
	}

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, "http://"+net.JoinHostPort(host, port)+"/v1/web/login-code", nil)
	if err != nil {
		return err
	}
	req.Header.Set("Authorization", "Bearer "+cfg.Token)
	// The token goes straight to the bridge: no proxy, no redirect.
	client := &http.Client{
		Transport:     &http.Transport{Proxy: nil, DisableKeepAlives: true},
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
	resp, err := client.Do(req)
	if err != nil {
		return errors.New("브리지가 꺼져 있습니다. kirok-bridge serve로 켠 뒤 다시 실행하세요")
	}
	defer resp.Body.Close()
	var got struct {
		URL      string `json:"url"`
		LocalURL string `json:"local_url"`
	}
	switch err := json.NewDecoder(io.LimitReader(resp.Body, 64<<10)).Decode(&got); {
	case resp.StatusCode == http.StatusServiceUnavailable:
		return errors.New("웹 보관함이 꺼져 있습니다. 설정 파일의 web 부분과 브리지 로그를 확인하세요")
	case resp.StatusCode == http.StatusUnauthorized:
		return errors.New("토큰이 맞지 않습니다. 브리지를 다시 시작하세요")
	case resp.StatusCode == http.StatusNotFound:
		return errors.New("돌고 있는 브리지가 옛 버전입니다. 브리지를 다시 시작하세요")
	case resp.StatusCode != http.StatusOK || err != nil || got.URL == "":
		return fmt.Errorf("브리지가 로그인 주소를 주지 않았습니다 (HTTP %d)", resp.StatusCode)
	}
	fmt.Fprintln(out, got.URL)
	if got.LocalURL != "" && got.LocalURL != got.URL {
		fmt.Fprintln(out, "이 PC에서만:", got.LocalURL)
	}
	fmt.Fprintln(out, "5분 안에 한 번만 쓸 수 있습니다.")
	return nil
}
