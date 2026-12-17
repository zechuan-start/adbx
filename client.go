package main

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	"strconv"
)

const socketName = "adbx"

type response struct {
	OK      bool   `json:"ok"`
	Code    string `json:"code"`
	Message string `json:"message"`
	// Dispatched is set on action errors: false means nothing reached the app. It is absent,
	// read as false, on errors raised before a request is taken (busy, unreadable request).
	Dispatched bool `json:"dispatched"`

	SHA256   string `json:"sha256"`
	PID      int    `json:"pid"`
	Prefix   string `json:"prefix"`
	IdleExit int    `json:"idle_exit"`

	Stable        bool     `json:"stable"`
	Toasts        []toast  `json:"toasts"`
	ToastsDropped int      `json:"toasts_dropped"`
	View          string   `json:"view"`
	Windows       []window `json:"windows"`
	Changes       []change `json:"changes"`
	FillActual    *string  `json:"fill_actual"`
	// FillUnverified: the field was not in the stable tree, so the text was not read back.
	FillUnverified bool `json:"fill_unverified"`
	// InputHidden: a tap brought up the keyboard or moved input focus, and the focused input
	// field shows less than its full height.
	InputHidden *inputHidden `json:"input_hidden"`
	// Matches: what wait or scroll --until found, as nodes of the returned tree.
	Matches []node `json:"matches"`

	Keyboard string `json:"keyboard"`
	// Image is a base64 PNG or JPEG of Width x Height pixels.
	Image  string `json:"image"`
	Width  int    `json:"width"`
	Height int    `json:"height"`
}

type toast struct {
	Text  string `json:"text"`
	Pkg   string `json:"pkg"`
	AgoMS int64  `json:"ago_ms"`
}

type window struct {
	ID      int    `json:"id"`
	Type    string `json:"type"`
	Title   string `json:"title"`
	Pkg     string `json:"pkg"`
	Partial bool   `json:"partial"`
	Nodes   []node `json:"nodes"`
}

type node struct {
	Ref   string   `json:"ref"`
	Depth int      `json:"depth"`
	Cls   string   `json:"cls"`
	Text  string   `json:"text"`
	Desc  string   `json:"desc"`
	Rid   string   `json:"rid"`
	Flags []string `json:"flags"`
}

type inputHidden struct {
	Node      node `json:"node"`
	VisiblePX int  `json:"visible_px"`
	HeightPX  int  `json:"height_px"`
}

type change struct {
	Op     string `json:"op"`
	Window int    `json:"window"`
	Node   node   `json:"node"`
}

// call sends one request over a fresh connection and returns the response. A server-side
// failure comes back as a *cliError carrying the server's code.
func call(ctx context.Context, d *device, req map[string]any) (*response, error) {
	conn, err := d.openAbstract(ctx, socketName)
	if err != nil {
		return nil, err
	}
	defer conn.Close()
	line, err := json.Marshal(req)
	if err != nil {
		return nil, err
	}
	if _, err := conn.Write(append(line, '\n')); err != nil {
		return nil, wrapConnErr(ctx, "internal", err)
	}
	// Full snapshots can be long: read the whole line, no 64 KiB scanner limit.
	raw, err := bufio.NewReader(conn).ReadBytes('\n')
	if err != nil {
		if timedOut(ctx, err) {
			return nil, timeoutError(ctx)
		}
		// The server was reached (adb answers FAIL when nothing listens), so it closed or died
		// mid-request; an action may already have run.
		return nil, &cliError{code: "internal", message: fmt.Sprintf("server closed the connection without a response (%v); run snapshot before retrying", err)}
	}
	var resp response
	if err := json.Unmarshal(raw, &resp); err != nil {
		return nil, &cliError{code: "internal", message: fmt.Sprintf("bad response from server: %v", err)}
	}
	if !resp.OK {
		if resp.Code == "" {
			return nil, &cliError{code: "internal", message: "bad response from server: error without a code"}
		}
		return nil, &cliError{code: resp.Code, message: resp.Message, dispatched: resp.Dispatched}
	}
	return &resp, nil
}

// checkResult rejects a successful snapshot, action or wait response that lacks what the
// formatter prints, so a malformed answer never reads as "no UI change".
func checkResult(r *response, want expect) error {
	bad := func(what string) error {
		// An action response arrives only after the action ran.
		return &cliError{code: "internal", message: "bad response from server: " + what, dispatched: want.acts}
	}
	if want.matches && len(r.Matches) == 0 {
		return bad("no matches")
	}
	if want.snapshot {
		if r.Windows == nil {
			return bad("snapshot without windows")
		}
		return nil
	}
	switch r.View {
	case "full", "page_changed":
		if r.Windows == nil {
			return bad(r.View + " view without windows")
		}
	case "diff":
		if r.Changes == nil {
			return bad("diff view without changes")
		}
		for _, c := range r.Changes {
			if changeMark(c.Op) == "" {
				return bad("unknown change op " + strconv.Quote(c.Op))
			}
		}
	default:
		return bad("unknown view " + strconv.Quote(r.View))
	}
	return nil
}
