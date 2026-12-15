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
	for _, r := range bad {
		if err := checkResult(r, false); err == nil {
			t.Errorf("checkResult(%+v) accepted", r)
		} else if ce := err.(*cliError); ce.code != "internal" || !ce.dispatched {
			t.Errorf("checkResult(%+v) = %v, want internal with dispatched", r, ce)
		}
	}
	good := []*response{
		{View: "diff", Changes: []change{}},
		{View: "diff", Changes: []change{{Op: "add"}, {Op: "remove"}, {Op: "change"}}},
		{View: "full", Windows: []window{}},
		{View: "page_changed", Windows: []window{}},
	}
	for _, r := range good {
		if err := checkResult(r, false); err != nil {
			t.Errorf("checkResult(%+v): %v", r, err)
		}
	}
	if err := checkResult(&response{}, true); err == nil {
		t.Error("snapshot without windows accepted")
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
