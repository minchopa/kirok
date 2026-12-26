package server

import (
	"context"
	"encoding/json"

	"github.com/Stopthinkingman/kirok/bridge/internal/config"
	"github.com/Stopthinkingman/kirok/bridge/internal/provider"
	"github.com/Stopthinkingman/kirok/bridge/internal/sinks"
)

// AfterCLI runs the CLI chosen in after_summary exactly as a summary runs it:
// same provider, no tools, empty work dir. It never touches the summary queue
// or the provider status shown to the app.
func AfterCLI(cfg *config.Config) sinks.RunCLI {
	name := cfg.AfterSummary.ToolName()
	if !sinks.IsCLI(name) {
		return nil
	}
	pc := cfg.Providers[name]
	if cfg.AfterSummary.Model != "" {
		pc.Model = cfg.AfterSummary.Model
	}
	p := provider.New(name, pc)
	return func(ctx context.Context, prompt string, schema []byte) (json.RawMessage, error) {
		raw, err := p.Run(ctx, provider.Request{Prompt: prompt, Schema: schema})
		if err != nil {
			// Only the code: the text of an error is not for the log or the note.
			return nil, sinks.CodeError(provider.CodeOf(err))
		}
		return raw, nil
	}
}
