package config

import (
	"bytes"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"reflect"
	"slices"

	"go.yaml.in/yaml/v3"
)

var (
	// ErrBadOrder: the requested order is not a permutation of the configured one.
	ErrBadOrder = errors.New("fallback_order must contain every configured provider exactly once")
	// ErrConfigChanged: the file was edited since the bridge started in a way the request does not know about.
	ErrConfigChanged = errors.New("the config file has changed: restart the bridge")
)

// Order returns the provider order in effect. The caller must not modify it.
// Safe for concurrent use with SaveOrder.
func (c *Config) Order() []string {
	if p := c.live.Load(); p != nil {
		return *p
	}
	if len(c.FallbackOrder) == 0 {
		return DefaultFallbackOrder
	}
	return c.FallbackOrder
}

// SaveOrder makes order the provider order: first in the file at path, then,
// only if that succeeded, for every following job. It can neither add nor
// remove a provider. Everything else in the file stays as it is on disk now,
// including edits made since the bridge started.
func (c *Config) SaveOrder(path string, order []string) error {
	c.saveMu.Lock()
	defer c.saveMu.Unlock()
	if len(order) == 0 || !samePermutation(c.Order(), order) {
		return ErrBadOrder
	}
	order = slices.Clone(order)
	if err := writeOrder(path, order); err != nil {
		return err
	}
	c.live.Store(&order)
	return nil
}

// samePermutation reports whether order names each provider of current once.
func samePermutation(current, order []string) bool {
	want := map[string]bool{}
	for _, p := range current {
		want[p] = true
	}
	for _, p := range order {
		if !want[p] {
			return false // unknown, not configured, or named twice
		}
		delete(want, p)
	}
	return len(want) == 0
}

func writeOrder(path string, order []string) error {
	// A symlinked config stays a symlink: the file it points to is replaced.
	path, err := filepath.EvalSymlinks(path)
	if err != nil {
		return err
	}
	before, err := os.ReadFile(path)
	if err != nil {
		return err
	}
	onDisk, err := Load(path)
	if err != nil {
		return err
	}
	if !samePermutation(onDisk.FallbackOrder, order) {
		return ErrConfigChanged
	}
	after, err := replaceOrder(before, order)
	if err != nil {
		return err
	}
	return replaceFile(path, before, after)
}

// replaceOrder edits only fallback_order, on the YAML nodes, so that comments
// and keys this version does not know survive.
func replaceOrder(data []byte, order []string) ([]byte, error) {
	dec := yaml.NewDecoder(bytes.NewReader(data))
	var doc yaml.Node
	if err := dec.Decode(&doc); err != nil {
		return nil, err
	}
	if err := dec.Decode(new(yaml.Node)); err != io.EOF {
		return nil, errors.New("the config file holds more than one YAML document")
	}
	if len(doc.Content) != 1 || doc.Content[0].Kind != yaml.MappingNode {
		return nil, errors.New("the config file is not a YAML mapping")
	}
	root := doc.Content[0]
	var old *yaml.Node
	for i := 0; i+1 < len(root.Content); i += 2 {
		if root.Content[i].Value == "fallback_order" {
			old = root.Content[i+1]
		}
	}
	if old == nil {
		old = &yaml.Node{}
		root.Content = append(root.Content, &yaml.Node{Kind: yaml.ScalarNode, Value: "fallback_order"}, old)
	}
	if old.Kind != yaml.SequenceNode {
		*old = yaml.Node{Kind: yaml.SequenceNode, HeadComment: old.HeadComment, LineComment: old.LineComment, FootComment: old.FootComment}
	}
	// An item moves together with its comment.
	items := map[string]*yaml.Node{}
	for _, n := range old.Content {
		if n.Kind == yaml.ScalarNode && items[n.Value] == nil {
			items[n.Value] = n
		}
	}
	old.Content = nil
	for _, p := range order {
		n := items[p]
		if n == nil {
			n = &yaml.Node{Kind: yaml.ScalarNode, Value: p}
		}
		old.Content = append(old.Content, n)
	}
	out, err := yaml.Marshal(&doc)
	if err != nil {
		return nil, err
	}
	// Never write a file that says anything else than before, the order aside.
	var was, is map[string]any
	if err := yaml.Unmarshal(data, &was); err != nil {
		return nil, err
	}
	if err := yaml.Unmarshal(out, &is); err != nil {
		return nil, err
	}
	var saved struct {
		Order []string `yaml:"fallback_order"`
	}
	if err := yaml.Unmarshal(out, &saved); err != nil {
		return nil, err
	}
	delete(was, "fallback_order")
	delete(is, "fallback_order")
	if !reflect.DeepEqual(was, is) || !slices.Equal(saved.Order, order) {
		return nil, errors.New("the order cannot be changed without changing the rest of the config file")
	}
	return out, nil
}

// replaceFile atomically replaces path (0600) unless it no longer holds before.
func replaceFile(path string, before, after []byte) error {
	dir := filepath.Dir(path)
	tmp, err := os.CreateTemp(dir, ".config-*.yaml") // created with 0600
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name()) // no-op after a successful rename
	err = tmp.Chmod(0o600)
	if err == nil {
		_, err = tmp.Write(after)
	}
	if err == nil {
		err = tmp.Sync()
	}
	if cerr := tmp.Close(); err == nil {
		err = cerr
	}
	if err != nil {
		return fmt.Errorf("write config: %w", err)
	}
	now, err := os.ReadFile(path)
	if err != nil {
		return err
	}
	if !bytes.Equal(now, before) {
		return ErrConfigChanged
	}
	if err := os.Rename(tmp.Name(), path); err != nil {
		return err
	}
	// Best effort: directories cannot be synced everywhere, and the rename is already in effect.
	if d, err := os.Open(dir); err == nil {
		_ = d.Sync()
		d.Close()
	}
	return nil
}
