// 配置注入入口：真正的实现在 core/profile（纯 Go，无 cgo/android 依赖，可在宿主上直接 go test）。
package main

import "clashtier/core/profile"

func composeProfile(profileYAML string, specJSON string) (string, error) {
	return profile.Compose(profileYAML, specJSON)
}
