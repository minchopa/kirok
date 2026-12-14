package sinks

import (
	"context"
	"errors"
	"net/url"
	"os"
	"strings"
)

type notion struct{ base, source string }

func (n notion) Name() string { return "notion" }
func rich(s string) []obj     { return []obj{{"type": "text", "text": obj{"content": s}}} }
func blocks(body string) []obj {
	var out []obj
	for _, line := range strings.Split(body, "\n") {
		kind := "paragraph"
		switch {
		case strings.HasPrefix(line, "## "):
			kind = "heading_2"
			line = line[3:]
		case strings.HasPrefix(line, "- [ ] "):
			kind = "to_do"
			line = line[6:]
		case strings.HasPrefix(line, "- "):
			kind = "bulleted_list_item"
			line = line[2:]
		}
		chars := []rune(line)
		for len(chars) > 0 {
			k := min(1000, len(chars))
			out = append(out, obj{"object": "block", "type": kind, kind: obj{"rich_text": rich(string(chars[:k]))}})
			chars = chars[k:]
		}
	}
	return out
}

func (n notion) Deliver(ctx context.Context, r Record) error {
	token := os.Getenv("KIROK_NOTION_TOKEN")
	if token == "" || n.source == "" {
		return errors.New("missing notion configuration")
	}
	query := obj{"filter": obj{"property": "Kirok ID", "rich_text": obj{"equals": r.key()}}}
	var old []string
	for {
		var page struct {
			Results []struct{ ID string }
			Next    string `json:"next_cursor"`
		}
		if err := request(ctx, "POST", n.base+"/data_sources/"+url.PathEscape(n.source)+"/query", token, query, &page); err != nil {
			return err
		}
		for _, p := range page.Results {
			old = append(old, p.ID)
		}
		if page.Next == "" {
			break
		}
		query["start_cursor"] = page.Next
	}
	doc := render(r)
	children := blocks(doc.Body)
	title := []rune(doc.Title)
	props := obj{"title": obj{"title": rich(string(title[:min(1000, len(title))]))}, "Kirok ID": obj{"rich_text": rich(r.key())}}
	var created struct{ ID string }
	count := min(100, len(children))
	if err := request(ctx, "POST", n.base+"/pages", token, obj{"parent": obj{"type": "data_source_id", "data_source_id": n.source}, "properties": props, "children": children[:count]}, &created); err != nil {
		return err
	}
	if created.ID == "" {
		return errors.New("missing page id")
	}
	for children = children[count:]; len(children) > 0; children = children[count:] {
		count = min(100, len(children))
		if err := request(ctx, "PATCH", n.base+"/blocks/"+url.PathEscape(created.ID)+"/children", token, obj{"children": children[:count]}, nil); err != nil {
			return err
		}
	}
	for _, id := range old {
		if err := request(ctx, "PATCH", n.base+"/pages/"+url.PathEscape(id), token, obj{"in_trash": true}, nil); err != nil {
			return err
		}
	}
	return nil
}
