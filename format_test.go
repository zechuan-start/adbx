package main

import (
	"bytes"
	"errors"
	"fmt"
	"strings"
	"testing"
)

func TestQuoteKeepsOneLine(t *testing.T) {
	f := &formatter{}
	got := f.quote("a\"b\\c\nd\x1be\u2028")
	want := `"a\"b\\c\nd\u001be\u2028"`
	if got != want {
		t.Fatalf("quote = %s, want %s", got, want)
	}
}

func TestQuoteTruncatesByRune(t *testing.T) {
	s := strings.Repeat("中", 105)
	got := (&formatter{}).quote(s)
	want := `"` + strings.Repeat("中", 100) + `"…(+5 chars)`
	if got != want {
		t.Fatalf("quote = %s, want %s", got, want)
	}
	if full := (&formatter{full: true}).quote(s); full != `"`+s+`"` {
		t.Fatalf("--full truncated: %s", full)
	}
}

func TestNodeLine(t *testing.T) {
	f := &formatter{}
	cases := []struct {
		n    node
		want string
	}{
		{node{Ref: "kqm1", Cls: "EditText", Text: "请输入手机号", Flags: []string{"hint", "focused"}}, `@kqm1 EditText "请输入手机号" [hint] [focused]`},
		{node{Ref: "kqm5", Cls: "ImageView", Rid: "iv_close"}, `@kqm5 ImageView #iv_close`},
		{node{Cls: "TextView", Text: "a", Rid: "title"}, `TextView "a"`},
		{node{Cls: "ImageButton", Desc: "返回"}, `ImageButton "返回"`},
		{node{Cls: "TextView", Text: "a", Desc: "b"}, `TextView "a" desc="b"`},
	}
	for _, c := range cases {
		if got := f.node(c.n); got != c.want {
			t.Errorf("node = %s, want %s", got, c.want)
		}
	}
}

func TestResultViews(t *testing.T) {
	var buf bytes.Buffer
	f := &formatter{w: &buf}
	f.result(&response{
		Stable:        false,
		Toasts:        []toast{{Text: "", Pkg: "p", AgoMS: 1200}},
		ToastsDropped: 2,
		View:          "page_changed",
		Windows: []window{
			{ID: 1, Type: "app", Title: "登录", Pkg: "com.x", Nodes: []node{{Depth: 1, Cls: "TextView", Text: "hi"}}},
			{ID: 2, Type: "ime"},
		},
	}, false)
	want := `toast <no text> (p, 1.2s ago)
(2 earlier toasts dropped)
unstable
page changed
# "登录" (com.x)
  TextView "hi"
# keyboard
`
	if buf.String() != want {
		t.Fatalf("got:\n%s\nwant:\n%s", buf.String(), want)
	}

	buf.Reset()
	f.result(&response{Stable: true, View: "diff", Changes: []change{}}, false)
	if buf.String() != "no UI change\n" {
		t.Fatalf("empty diff printed %q", buf.String())
	}

	buf.Reset()
	f.result(&response{
		Stable:  true,
		Matches: []node{{Ref: "kqm12", Cls: "TextView", Text: "张三"}},
		View:    "diff",
		Changes: []change{{Op: "add", Node: node{Ref: "kqm12", Cls: "TextView", Text: "张三"}}},
	}, false)
	want = `match @kqm12 TextView "张三"
+ @kqm12 TextView "张三"
`
	if buf.String() != want {
		t.Fatalf("got:\n%s\nwant:\n%s", buf.String(), want)
	}
}

func TestParseArgs(t *testing.T) {
	bad := [][]string{
		{"tap"}, {"tap", "kqm1"}, {"tap", "1"}, {"tap", "text="}, {"tap", "label=登录"},
		{"scroll", "sideways"}, {"scroll", "@a1", "up", "down"}, {"scroll", "down", "--until"},
		{"scroll", "down", "--until", "@a1"}, {"fill", "@a1"}, {"fill", "登录", "x"},
		{"wait"}, {"wait", "@a1"}, {"wait", "text=a", "text=b"}, {"wait", "--timeout", "21s", "text=a"},
		{"wait", "--timeout", "0s", "text=a"}, {"wait", "--gone=1", "text=a"},
		{"key", "menu"}, {"open", "--idle", "1.5s"}, {"open", "--idle", "2147483648s"},
		{"snapshot", "--json"}, {"nope"},
	}
	for _, args := range bad {
		if _, err := parse(args[0], args[1:]); err == nil {
			t.Errorf("parse(%q) accepted", args)
		}
	}
	good := [][]string{
		{"tap", "@a1"}, {"tap", "--long", "10", "20"}, {"tap", "text=登录"}, {"tap", "--long", "id=iv_close"},
		{"scroll", "down"}, {"scroll", "@a1", "up"}, {"scroll", "left"}, {"scroll", "id=list", "right"},
		{"scroll", "down", "--until", "text~=张三"}, {"scroll", "--until=text=a=b", "@a1", "down"},
		{"fill", "@a1", ""}, {"fill", "@a1", "--long"}, {"fill", "text=请输入手机号", "138"},
		{"wait", "text=提交成功"}, {"wait", "--gone", "--timeout", "20s", "text~=加载"},
		{"open", "--idle=0"}, {"snapshot", "--full"},
	}
	for _, args := range good {
		if _, err := parse(args[0], args[1:]); err != nil {
			t.Errorf("parse(%q): %v", args, err)
		}
	}
}

func TestParseTargetAndSelector(t *testing.T) {
	cases := []struct {
		arg  string
		want map[string]any
	}{
		{"@kqm1", map[string]any{"ref": "kqm1"}},
		{"text=登录", map[string]any{"sel": map[string]string{"text": "登录"}}},
		{"text~=a=b", map[string]any{"sel": map[string]string{"text_contains": "a=b"}}},
		{"id=iv_close", map[string]any{"sel": map[string]string{"id": "iv_close"}}},
	}
	for _, c := range cases {
		req := map[string]any{}
		if err := parseTarget(c.arg, req); err != nil {
			t.Errorf("parseTarget(%q): %v", c.arg, err)
			continue
		}
		if fmt.Sprint(req) != fmt.Sprint(c.want) {
			t.Errorf("parseTarget(%q) = %v, want %v", c.arg, req, c.want)
		}
	}
}

func TestWaitRequest(t *testing.T) {
	cases := []struct {
		args []string
		want string
	}{
		{[]string{"text=a"}, `map[cmd:wait sel:map[text:a] timeout_ms:10000]`},
		{[]string{"--timeout=1500ms", "--gone", "id=pb"}, `map[cmd:wait gone:true sel:map[id:pb] timeout_ms:1500]`},
		{[]string{"text~=加载", "--timeout", "20s"}, `map[cmd:wait sel:map[text_contains:加载] timeout_ms:20000]`},
	}
	for _, c := range cases {
		req, err := waitRequest(c.args)
		if err != nil {
			t.Fatalf("waitRequest(%q): %v", c.args, err)
		}
		if got := fmt.Sprint(req); got != c.want {
			t.Errorf("waitRequest(%q) = %s, want %s", c.args, got, c.want)
		}
	}
}

func TestEmptySerialIsRejected(t *testing.T) {
	_, err := dispatch([]string{"-s", "", "snapshot"})
	var ue *usageError
	if !errors.As(err, &ue) {
		t.Fatalf(`-s "" gave %v, want a usage error`, err)
	}
}

type failingWriter struct{}

func (failingWriter) Write([]byte) (int, error) { return 0, errors.New("disk full") }

func TestResultReportsWriteError(t *testing.T) {
	f := &formatter{w: failingWriter{}}
	if err := f.result(&response{Stable: true, View: "diff", Changes: []change{}}, false); err == nil {
		t.Fatal("write error was dropped")
	}
}
