package main

import (
	"fmt"
	"io"
	"strings"
	"unicode/utf8"
)

// maxTextRunes is the per-string display limit unless --full is given.
const maxTextRunes = 100

type formatter struct {
	w    io.Writer
	full bool
	err  error // first write error; later lines are skipped
}

func (f *formatter) line(s string) {
	if f.err == nil {
		_, f.err = fmt.Fprintln(f.w, s)
	}
}

// result prints a snapshot, action or wait result: toasts, unstable, text check, hidden input
// field, matches, then the view. It returns the first write error.
func (f *formatter) result(r *response, isSnapshot bool) error {
	for _, t := range r.Toasts {
		text := "<no text>"
		if t.Text != "" {
			text = f.quote(t.Text)
		}
		f.line(fmt.Sprintf("toast %s (%s, %.1fs ago)", text, t.Pkg, float64(t.AgoMS)/1000))
	}
	if r.ToastsDropped > 0 {
		f.line(fmt.Sprintf("(%d earlier toasts dropped)", r.ToastsDropped))
	}
	if !r.Stable {
		f.line("unstable")
	}
	if r.FillActual != nil {
		f.line("text differs: " + f.quote(*r.FillActual))
	}
	if r.FillUnverified {
		f.line("text not verified: field is no longer on screen")
	}
	if h := r.InputHidden; h != nil {
		f.line(fmt.Sprintf("input not fully visible: %s (%d of %d px visible)", f.node(h.Node), h.VisiblePX, h.HeightPX))
	}
	for _, m := range r.Matches {
		f.line("match " + f.node(m))
	}
	switch {
	case isSnapshot || r.View == "full":
		f.windows(r.Windows)
	case r.View == "page_changed":
		f.line("page changed")
		f.windows(r.Windows)
	case len(r.Changes) == 0:
		f.line("no UI change")
	default:
		for _, c := range r.Changes {
			f.line(changeMark(c.Op) + " " + f.node(c.Node))
		}
	}
	return f.err
}

// changeMark returns "" for an unknown op; checkResult rejects those first.
func changeMark(op string) string {
	switch op {
	case "add":
		return "+"
	case "remove":
		return "-"
	case "change":
		return "~"
	default:
		return ""
	}
}

func (f *formatter) windows(ws []window) {
	for _, w := range ws {
		f.line(f.header(w))
		for _, n := range w.Nodes {
			f.line(strings.Repeat("  ", n.Depth) + f.node(n))
		}
	}
}

func (f *formatter) header(w window) string {
	if w.Type == "ime" {
		return "# keyboard"
	}
	var h string
	switch {
	case w.Title != "" && w.Pkg != "":
		h = "# " + f.quote(w.Title) + " (" + w.Pkg + ")"
	case w.Title != "":
		h = "# " + f.quote(w.Title)
	case w.Pkg != "":
		h = "# " + w.Pkg
	default:
		h = fmt.Sprintf("# window %d", w.ID)
	}
	if w.Partial {
		h += " [partial]"
	}
	return h
}

// node renders one node on one line: ref, class, text or resource id, flags.
func (f *formatter) node(n node) string {
	var b strings.Builder
	if n.Ref != "" {
		b.WriteString("@" + n.Ref + " ")
	}
	b.WriteString(n.Cls)
	switch {
	case n.Text != "":
		b.WriteString(" " + f.quote(n.Text))
		if n.Desc != "" && n.Desc != n.Text {
			b.WriteString(" desc=" + f.quote(n.Desc))
		}
	case n.Desc != "":
		b.WriteString(" " + f.quote(n.Desc))
	case n.Rid != "":
		b.WriteString(" #" + n.Rid)
	}
	for _, flag := range n.Flags {
		b.WriteString(" [" + flag + "]")
	}
	return b.String()
}

// quote escapes app text so it always stays on one line inside double quotes, then truncates.
func (f *formatter) quote(s string) string {
	rest := 0
	if !f.full {
		if n := utf8.RuneCountInString(s); n > maxTextRunes {
			rest = n - maxTextRunes
			s = string([]rune(s)[:maxTextRunes])
		}
	}
	q := `"` + escape(s) + `"`
	if rest > 0 {
		q += fmt.Sprintf("…(+%d chars)", rest)
	}
	return q
}

func escape(s string) string {
	var b strings.Builder
	for _, r := range s {
		switch {
		case r == '"':
			b.WriteString(`\"`)
		case r == '\\':
			b.WriteString(`\\`)
		case r == '\n':
			b.WriteString(`\n`)
		case r == '\r':
			b.WriteString(`\r`)
		case r == '\t':
			b.WriteString(`\t`)
		case r < 0x20, r == 0x7f, r >= 0x80 && r < 0xa0, r == 0x2028, r == 0x2029:
			fmt.Fprintf(&b, `\u%04x`, r)
		default:
			b.WriteRune(r)
		}
	}
	return b.String()
}
