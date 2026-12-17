package main

import (
	"bytes"
	"errors"
	"fmt"
	"strings"
	"testing"
	"time"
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

func TestResultInputHidden(t *testing.T) {
	cases := []struct {
		h    inputHidden
		want string
	}{
		{inputHidden{Node: node{Ref: "kqm17", Cls: "EditText", Text: "1600", Flags: []string{"focused"}}, VisiblePX: 60, HeightPX: 132},
			`input not fully visible: @kqm17 EditText "1600" [focused] (60 of 132 px visible)`},
		{inputHidden{Node: node{Cls: "EditText", Rid: "et_quantity"}, VisiblePX: 0, HeightPX: 132},
			`input not fully visible: EditText #et_quantity (0 of 132 px visible)`},
	}
	for _, c := range cases {
		var buf bytes.Buffer
		h := c.h
		(&formatter{w: &buf}).result(&response{Stable: true, InputHidden: &h, View: "diff", Changes: []change{}}, false)
		want := c.want + "\nno UI change\n"
		if buf.String() != want {
			t.Errorf("got:\n%s\nwant:\n%s", buf.String(), want)
		}
	}
}

func TestParseArgs(t *testing.T) {
	bad := [][]string{
		{"tap"}, {"tap", "kqm1"}, {"tap", "1"}, {"tap", "text="}, {"tap", "label=登录"},
		{"scroll", "sideways"}, {"scroll", "@a1", "up", "down"}, {"scroll", "down", "--until"},
		{"scroll", "down", "--until", "@a1"}, {"fill", "@a1"}, {"fill", "登录", "x"},
		{"wait"}, {"wait", "@a1"}, {"wait", "text=a", "text=b"}, {"wait", "--timeout", "21s", "text=a"},
		{"wait", "--timeout", "0s", "text=a"}, {"wait", "--gone=1", "text=a"}, {"wait", "--gone", "@"},
		{"wait", "--gone", "@a1", "text=a"},
		{"key", "menu"}, {"open", "--idle", "1.5s"}, {"open", "--idle", "2147483648s"},
		{"snapshot", "--json"}, {"nope"},
		{"tap", "--long", "--hold", "1s", "@a1"}, {"tap", "--hold", "0s", "@a1"}, {"tap", "--hold", "11s", "@a1"},
		{"scroll", "down", "--to-end", "--until", "text=a"}, {"swipe", "1", "2", "3"}, {"swipe", "1", "2", "3", "-4"},
		{"swipe", "1", "2", "3", "4", "--duration", "0s"}, {"drag", "@a1"}, {"drag", "@a1", "5"},
		{"pinch"}, {"pinch", "@a1", "wide"}, {"pinch", "@a1", "in", "out"}, {"keyboard", "show"},
		{"keyboard", "hide", "now"}, {"screenshot"}, {"screenshot", "a.gif"}, {"screenshot", "a.png", "b.png"},
		{"scroll", "down", "--max", "5"}, {"scroll", "down", "--to-end", "--max", "0"},
		{"scroll", "down", "--to-end", "--max", "51"}, {"scroll", "down", "--to-end", "--max", "1.5"},
		{"snapshot", "--all=1"},
	}
	for _, args := range bad {
		if _, _, err := parse(args[0], args[1:]); err == nil {
			t.Errorf("parse(%q) accepted", args)
		}
	}
	good := [][]string{
		{"tap", "@a1"}, {"tap", "--long", "10", "20"}, {"tap", "text=登录"}, {"tap", "--long", "id=iv_close"},
		{"scroll", "down"}, {"scroll", "@a1", "up"}, {"scroll", "left"}, {"scroll", "id=list", "right"},
		{"scroll", "down", "--until", "text~=张三"}, {"scroll", "--until=text=a=b", "@a1", "down"},
		{"fill", "@a1", ""}, {"fill", "@a1", "--long"}, {"fill", "text=请输入手机号", "138"},
		{"wait", "text=提交成功"}, {"wait", "--gone", "--timeout", "20s", "text~=加载"}, {"wait", "@a1", "--gone"},
		{"open", "--idle=0"}, {"snapshot", "--full"}, {"snapshot", "--all", "--full"},
		{"scroll", "up", "--to-end", "--max", "30"}, {"scroll", "@a1", "down", "--max=1", "--until", "text=a"},
		{"keyboard"}, {"keyboard", "hide"}, {"screenshot", "a.PNG"}, {"screenshot", "--refs", "shots/a.jpeg"},
	}
	for _, args := range good {
		if _, _, err := parse(args[0], args[1:]); err != nil {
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
		{[]string{"--gone", "@kqm5"}, `map[cmd:wait gone:true ref:kqm5 timeout_ms:10000]`},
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

func TestGestureRequests(t *testing.T) {
	cases := []struct {
		build func([]string) (map[string]any, error)
		args  []string
		want  string
	}{
		{tapRequest, []string{"@a1"}, `map[cmd:tap ref:a1]`},
		{tapRequest, []string{"--long", "@a1"}, `map[cmd:tap hold_ms:1000 ref:a1]`},
		{tapRequest, []string{"--hold=800ms", "10", "20"}, `map[cmd:tap hold_ms:800 x:10 y:20]`},
		{scrollRequest, []string{"id=list", "down", "--to-end"}, `map[cmd:scroll dir:down sel:map[id:list] to_end:true]`},
		{scrollRequest, []string{"up", "--to-end", "--max", "30"}, `map[cmd:scroll dir:up max_swipes:30 to_end:true]`},
		{swipeRequest, []string{"100", "2000", "100", "500"},
			`map[cmd:swipe duration_ms:300 from:map[x:100 y:2000] hold_ms:0 to:map[x:100 y:500]]`},
		{swipeRequest, []string{"--hold", "1s", "1", "2", "3", "4", "--duration=2s"},
			`map[cmd:swipe duration_ms:2000 from:map[x:1 y:2] hold_ms:1000 to:map[x:3 y:4]]`},
		{dragRequest, []string{"@a1", "text=目标"},
			`map[cmd:swipe duration_ms:1000 from:map[ref:a1] hold_ms:1000 to:map[sel:map[text:目标]]]`},
		{dragRequest, []string{"--hold", "0s", "id=a", "@b2"},
			`map[cmd:swipe duration_ms:1000 from:map[sel:map[id:a]] hold_ms:0 to:map[ref:b2]]`},
		{pinchRequest, []string{"out"}, `map[cmd:pinch dir:out]`},
		{pinchRequest, []string{"id=map", "in"}, `map[cmd:pinch dir:in sel:map[id:map]]`},
	}
	for _, c := range cases {
		req, err := c.build(c.args)
		if err != nil {
			t.Fatalf("%q: %v", c.args, err)
		}
		if got := fmt.Sprint(req); got != c.want {
			t.Errorf("%q = %s, want %s", c.args, got, c.want)
		}
	}
}

func TestScrollLimit(t *testing.T) {
	cases := []struct {
		args []string
		want time.Duration
	}{
		{[]string{"down"}, commandTimeout},
		{[]string{"down", "--to-end", "--max", "3"}, commandTimeout},
		{[]string{"down", "--to-end", "--max", "10"}, commandTimeout},
		{[]string{"down", "--until", "text=a", "--max", "11"}, commandTimeout + 2*time.Second},
		{[]string{"down", "--to-end", "--max", "50"}, commandTimeout + 80*time.Second},
	}
	for _, c := range cases {
		_, limit, err := parse("scroll", c.args)
		if err != nil {
			t.Fatalf("%q: %v", c.args, err)
		}
		if limit != c.want {
			t.Errorf("%q: limit %s, want %s", c.args, limit, c.want)
		}
	}
	if _, limit, _ := parse("snapshot", nil); limit != commandTimeout {
		t.Errorf("snapshot limit %s, want %s", limit, commandTimeout)
	}
}

func TestTimeoutMessageNamesLimit(t *testing.T) {
	ctx, cancel := withLimit(42 * time.Second)
	defer cancel()
	if got := timeoutError(ctx).message; got != "no response within 42s" {
		t.Errorf("message %q", got)
	}
}

func TestEmptySerialIsRejected(t *testing.T) {
	err := dispatch([]string{"-s", "", "snapshot"})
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
