package main

import "testing"

func TestCheckResult(t *testing.T) {
	bad := []*response{
		{View: "diff"},
		{View: "full"},
		{View: "page_changed"},
		{View: ""},
		{View: "tree", Windows: []window{}},
		{View: "diff", Changes: []change{{Op: "move"}}},
	}
	action := expect{acts: true}
	for _, r := range bad {
		if err := checkResult(r, action); err == nil {
			t.Errorf("checkResult(%+v) accepted", r)
		} else if ce := err.(*cliError); ce.code != "internal" || !ce.dispatched {
			t.Errorf("checkResult(%+v) = %v, want internal with dispatched", r, ce)
		}
	}
	// wait injects nothing: a bad response must not claim the action may have run.
	if err := checkResult(&response{View: "diff"}, expect{}); err == nil || err.(*cliError).dispatched {
		t.Errorf("bad wait response gave %v, want internal without dispatched", err)
	}
	// A wait or scroll --until success without matches never reads as "no UI change".
	if err := checkResult(&response{View: "diff", Changes: []change{}}, expect{matches: true}); err == nil {
		t.Error("response without matches accepted")
	}
	found := &response{View: "diff", Changes: []change{}, Matches: []node{{Cls: "TextView"}}}
	if err := checkResult(found, expect{matches: true}); err != nil {
		t.Errorf("response with matches: %v", err)
	}
	good := []*response{
		{View: "diff", Changes: []change{}},
		{View: "diff", Changes: []change{{Op: "add"}, {Op: "remove"}, {Op: "change"}}},
		{View: "full", Windows: []window{}},
		{View: "page_changed", Windows: []window{}},
	}
	for _, r := range good {
		if err := checkResult(r, action); err != nil {
			t.Errorf("checkResult(%+v): %v", r, err)
		}
	}
	if err := checkResult(&response{}, expect{snapshot: true}); err == nil {
		t.Error("snapshot without windows accepted")
	}
}

func TestExpectFor(t *testing.T) {
	cases := []struct {
		req  map[string]any
		want expect
	}{
		{map[string]any{"cmd": "snapshot"}, expect{snapshot: true}},
		{map[string]any{"cmd": "tap", "ref": "a1"}, expect{acts: true}},
		{map[string]any{"cmd": "scroll", "dir": "down"}, expect{acts: true}},
		{map[string]any{"cmd": "scroll", "dir": "down", "until": map[string]string{"text": "a"}}, expect{acts: true, matches: true}},
		{map[string]any{"cmd": "wait", "sel": map[string]string{"text": "a"}}, expect{matches: true}},
		{map[string]any{"cmd": "wait", "sel": map[string]string{"text": "a"}, "gone": true}, expect{}},
		{map[string]any{"cmd": "scroll", "dir": "down", "to_end": true}, expect{acts: true}},
		{map[string]any{"cmd": "swipe"}, expect{acts: true}},
		{map[string]any{"cmd": "pinch", "dir": "in"}, expect{acts: true}},
		{map[string]any{"cmd": "hide_keyboard"}, expect{acts: true}},
	}
	for _, c := range cases {
		if got := expectFor(c.req); got != c.want {
			t.Errorf("expectFor(%v) = %+v, want %+v", c.req, got, c.want)
		}
	}
}

func TestParseServerSocket(t *testing.T) {
	cases := []struct{ sock, host, port string }{
		{"tcp:5038", "127.0.0.1", "5038"},
		{"tcp:localhost:5037", "localhost", "5037"},
		{"tcp:[::1]:5037", "::1", "5037"},
	}
	for _, c := range cases {
		host, port, err := parseServerSocket(c.sock)
		if err != nil || host != c.host || port != c.port {
			t.Errorf("parseServerSocket(%q) = %q, %q, %v; want %q, %q", c.sock, host, port, err, c.host, c.port)
		}
	}
	for _, sock := range []string{"local:/tmp/adb", "tcp:", "tcp:::1:5037", "tcp:host:x", "tcp:70000"} {
		if _, _, err := parseServerSocket(sock); err == nil {
			t.Errorf("parseServerSocket(%q) accepted", sock)
		}
	}
}
