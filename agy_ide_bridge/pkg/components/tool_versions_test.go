package components

import (
 "strings"
 "testing"
)

func TestOnlineToolVersionFilters(t *testing.T){
 nodes,err:=nodeChoices("[{\"version\":\"v25.0.0\",\"lts\":false,\"files\":[\"linux-arm64\"]},{\"version\":\"v24.1.0\",\"lts\":\"LTS\",\"files\":[\"linux-arm64\"]},{\"version\":\"v22.1.0\",\"lts\":\"LTS\",\"files\":[\"linux-x64\"]},{\"version\":\"v24.1.0\",\"lts\":\"LTS\",\"files\":[\"linux-arm64\"]}]")
 if err!=nil||len(nodes)!=1||nodes[0].version!="v24.1.0"||nodes[0].sha!=""{t.Fatalf("%+v %v",nodes,err)}
 digest:=strings.Repeat("a",64)
 body:="[{\"version\":\"go1.26.1\",\"stable\":true,\"files\":[{\"filename\":\"go1.26.1.linux-arm64.tar.gz\",\"os\":\"linux\",\"arch\":\"arm64\",\"kind\":\"archive\",\"sha256\":\""+digest+"\"}]},{\"version\":\"go1.27rc1\",\"stable\":false,\"files\":[]}]"
 gos,err:=goChoices(body)
 if err!=nil||len(gos)!=1||gos[0].sha!=digest||gos[0].version!="go1.26.1"{t.Fatalf("%+v %v",gos,err)}
}
