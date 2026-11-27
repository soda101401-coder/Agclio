package codex

import (
	"reflect"
	"strings"
	"testing"
)

func TestCloudCommandIsTyped(t *testing.T) {
	r := cloudRequest{Operation: "submit", Environment: "env_123", Branch: "main", Prompt: "-hello; $(pwd)"}
	args, err := r.args()
	if err != nil || !reflect.DeepEqual(args, []string{"cloud","exec","--env","env_123","--attempts","1","--branch","main","--","-hello; $(pwd)"}) {
		t.Fatalf("unexpected args: %v %v", args, err)
	}
	r.Environment = "--help"
	if _, err := r.args(); err == nil { t.Fatal("accepted flag as environment") }
	r = cloudRequest{Operation:"apply",TaskID:"task_123",Attempt:2}
	args, err = r.args()
	if err != nil || !reflect.DeepEqual(args, []string{"cloud","diff","task_123","--attempt","2"}) { t.Fatalf("%v %v",args,err) }
	if _, err := (cloudRequest{Operation:"shell"}).args(); err == nil { t.Fatal("accepted arbitrary operation") }
}

func TestCloudOutputLimitAndDigest(t *testing.T) {
	var buffer boundedCloudBuffer
	data := strings.Repeat("a", cloudOutputLimit+1)
	n, err := buffer.Write([]byte(data))
	if n != len(data) || err != nil || !buffer.overflow || buffer.Len() != cloudOutputLimit { t.Fatal("output limit failed") }
	if cloudDigest("patch") == cloudDigest("patch\n") { t.Fatal("digest does not bind exact bytes") }
}
