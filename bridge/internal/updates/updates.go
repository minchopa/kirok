// Package updates proxies selected GitHub release assets via the local gh login.
package updates

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"os/exec"
	"regexp"
	"strconv"
	"strings"

	"github.com/Stopthinkingman/kirok/bridge/internal/config"
)

const MaxSize = 150 << 20

var filename = regexp.MustCompile(`^[A-Za-z0-9._-]+$`)

func Allowed(name string) bool {
	return (name == "SHA256SUMS" || strings.HasSuffix(name, ".apk")) && filename.MatchString(name) && !strings.Contains(name, "..")
}

type Runner func(context.Context, io.Writer, ...string) error

func GH(binary string) Runner {
	if binary == "" {
		binary = "gh"
	}
	return func(ctx context.Context, out io.Writer, args ...string) error {
		cmd := exec.CommandContext(ctx, binary, args...)
		cmd.Stdout = out
		// Leave stderr disconnected. It can contain credentials.
		return cmd.Run()
	}
}

type Asset struct {
	Name string `json:"name"`
	Size int64  `json:"size"`
	URL  string `json:"url"`
	id   int64
}
type Release struct {
	Tag    string  `json:"tag_name"`
	Name   string  `json:"name"`
	Body   string  `json:"body"`
	Assets []Asset `json:"assets"`
}

type Client struct {
	Config config.UpdatesConfig
	Run    Runner
}

// Bound stdout even when GitHub returns more bytes than advertised.
type bounded struct {
	dst       io.Writer
	remaining int64
}

func (b *bounded) Write(p []byte) (int, error) {
	if int64(len(p)) > b.remaining {
		return 0, errors.New("output exceeds limit")
	}
	n, err := b.dst.Write(p)
	b.remaining -= int64(n)
	return n, err
}

func (c Client) Latest(ctx context.Context) (Release, error) {
	var buf bytes.Buffer
	if err := c.Run(ctx, &bounded{&buf, 4 << 20}, "api", "repos/"+c.Config.Repo+"/releases/latest"); err != nil {
		return Release{}, err
	}
	var raw struct {
		Tag        string `json:"tag_name"`
		Name, Body string
		Assets     []struct {
			Name     string
			Size, ID int64
		}
	}
	if json.Unmarshal(buf.Bytes(), &raw) != nil || raw.Tag == "" {
		return Release{}, errors.New("invalid release")
	}
	rel := Release{Tag: raw.Tag, Name: raw.Name, Body: raw.Body, Assets: []Asset{}}
	for _, a := range raw.Assets {
		if Allowed(a.Name) && a.Size > 0 && a.Size <= MaxSize && a.ID > 0 {
			rel.Assets = append(rel.Assets, Asset{Name: a.Name, Size: a.Size, URL: "/v1/updates/asset/" + a.Name, id: a.ID})
		}
	}
	return rel, nil
}

// Download by immutable ID so a tag change cannot redirect an approved name.
func (c Client) Download(ctx context.Context, a Asset, out io.Writer) error {
	if a.id <= 0 || a.Size <= 0 || a.Size > MaxSize || !Allowed(a.Name) {
		return errors.New("invalid asset")
	}
	dst := &bounded{out, a.Size}
	err := c.Run(ctx, dst, "api", "repos/"+c.Config.Repo+"/releases/assets/"+strconv.FormatInt(a.id, 10), "-H", "Accept: application/octet-stream")
	if err == nil && dst.remaining != 0 {
		return io.ErrUnexpectedEOF
	}
	return err
}
