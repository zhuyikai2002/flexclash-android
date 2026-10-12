package mobile

import (
	"github.com/metacubex/mihomo/config"
	"github.com/metacubex/mihomo/hub/executor"
)

type configAlias = config.Config

func parseForTest(path string) (*config.Config, error) {
	return executor.ParseWithPath(path)
}
