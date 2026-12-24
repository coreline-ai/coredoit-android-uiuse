package catalog

import (
	"encoding/json"
	"os"
	"slices"
	"strings"
	"testing"
)

const repo = "../../"

func read(t *testing.T, path string) []byte {
	t.Helper()
	raw, err := os.ReadFile(repo + path)
	if err != nil {
		t.Fatal(err)
	}
	return raw
}

// The Python bridge, the device app and this list describe one tool in the same words.
func TestToolsMatchTheBridgeAndTheApp(t *testing.T) {
	source := string(read(t, "android/app/src/main/kotlin/com/coredoit/coredoit_android_use/mcp/ScreenTools.kt"))
	theirs := map[string]Tool{}
	required := 0
	for _, file := range []string{"android_tools", "text_tools", "visual_tools"} {
		raw := read(t, "tool/smoke/"+file+".json")
		var tools []Tool
		if json.Unmarshal(raw, &tools) != nil {
			var wrapped struct{ Tools []Tool }
			if err := json.Unmarshal(raw, &wrapped); err != nil {
				t.Fatal(file, err)
			}
			tools = wrapped.Tools
			required = len(tools)
		}
		for _, tool := range tools {
			theirs[tool.Name] = tool
		}
	}
	for _, tool := range All {
		if other, ok := theirs[tool.Name]; ok {
			delete(theirs, tool.Name)
			if tool.Description != other.Description || !SameSchema(tool.InputSchema, other.InputSchema) ||
				(tool.Annotations == nil) != (other.Annotations == nil) {
				t.Error("differs from the bridge:", tool.Name)
			}
		}
		if tool.Use == Required {
			required--
		}
		if tool.Name == SwitchApp || tool.Name == "android_click_sequence" {
			if words, _ := json.Marshal(tool.Description); !strings.Contains(source, string(words)) {
				t.Error("differs from the app:", tool.Name)
			}
		}
	}
	if len(theirs) > 0 || required != 0 {
		t.Error("missing:", theirs, "required left over:", required)
	}
}

func TestListIsConsistent(t *testing.T) {
	seen := map[string]bool{}
	for _, tool := range All {
		if seen[tool.Name] || tool.Description == "" || len(tool.InputSchema) == 0 ||
			!slices.Contains([]string{Manage, Required, Optional, Hidden}, tool.Use) {
			t.Error("bad entry:", tool.Name, tool.Use)
		}
		seen[tool.Name] = true
		if Looks(tool.Name) && !strings.Contains(string(tool.Annotations), `"readOnlyHint": true`) {
			t.Error("looks, but is not marked read only:", tool.Name)
		}
	}
	for _, tool := range Shown() {
		if tool.Name == Screenshot || tool.Use != "" {
			t.Error("shown:", tool)
		}
	}
	for _, name := range []string{"android_click", "android_gesture", "android_new", End, SwitchApp, OpenApp} {
		if Looks(name) {
			t.Error("may act:", name)
		}
	}
}
