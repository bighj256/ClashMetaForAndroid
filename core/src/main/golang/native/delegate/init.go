package delegate

import (
	"errors"
	"fmt"
	"net/netip"
	"os"
	"path/filepath"
	"runtime/debug"
	"strings"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/metacubex/mihomo/component/process"
	"github.com/metacubex/mihomo/log"

	"cfa/native/app"
	"cfa/native/platform"

	"github.com/metacubex/mihomo/component/dialer"
	"github.com/metacubex/mihomo/constant"
)

var (
	errBlocked       = errors.New("blocked")
	errTunLoopback   = errors.New("blocked tun self-loopback")
	errProtectFailed = errors.New("vpn protect socket failed")
	tunPrefix4       = netip.MustParsePrefix("172.19.0.0/30")
	tunPrefix6       = netip.MustParsePrefix("fdfe:dcba:9876::/126")
	lastProtectWarn  atomic.Int64
)
var crashOutputFile *os.File

func setupCrashOutput(home string) {
	if home == "" {
		return
	}
	_ = os.MkdirAll(home, 0o700)
	crashPath := filepath.Join(home, "go_crash.log")
	if data, err := os.ReadFile(crashPath); err == nil && len(data) > 0 {
		_ = os.WriteFile(filepath.Join(home, "go_crash_last.log"), data, 0o600)
		preview := string(data)
		if len(preview) > 2048 {
			preview = preview[:2048]
		}
		log.Errorln("[CRASH_PREV] Previous Go crash detected:\n%s", preview)
	}
	f, err := os.OpenFile(crashPath, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600)
	if err != nil {
		return
	}
	if err := debug.SetCrashOutput(f, debug.CrashOptions{}); err == nil {
		crashOutputFile = f
	} else {
		_ = f.Close()
	}
}

func Init(home, versionName, gitVersion string, platformVersion int) {
	setupCrashOutput(home)
	log.Infoln("Init core, home: %s, versionName: %s, gitVersion: %s, platformVersion: %d", home, versionName, gitVersion, platformVersion)
	constant.SetHomeDir(home)
	// gitVersion = ${CURRENT_BRANCH}_${COMMIT_HASH}_${COMPILE_TIME}
	if versions := strings.Split(gitVersion, "_"); len(versions) == 3 {
		constant.Version = fmt.Sprintf("%s-%s-CMFA-%s", strings.ToLower(versions[0]), versions[1], strings.ToLower(versionName))
		constant.BuildTime = versions[2]
	} else {
		constant.Version = gitVersion
	}
	constant.Version = strings.ToLower(constant.Version)
	app.ApplyVersionName(versionName)
	app.ApplyPlatformVersion(platformVersion)

	process.DefaultPackageNameResolver = func(metadata *constant.Metadata) (string, error) {
		src, dst := metadata.RawSrcAddr, metadata.RawDstAddr

		if src == nil || dst == nil {
			return "", process.ErrInvalidNetwork
		}

		uid := app.QuerySocketUid(metadata.RawSrcAddr, metadata.RawDstAddr)
		if uid >= 0 {
			metadata.Uid = uint32(uid)
		}
		pkg := app.QueryAppByUid(uid)

		log.Debugln("[PKG] %s --> %s by %d[%s]", metadata.SourceAddress(), metadata.RemoteAddress(), uid, pkg)

		return pkg, nil
	}

	dialer.DefaultSocketHook = func(network, address string, conn syscall.RawConn) error {
		if platform.ShouldBlockConnection() {
			return errBlocked
		}

		// Never allow outbound sockets to dial our own TUN virtual subnet (172.19.0.0/30 or fdfe:dcba:9876::/126),
		// which would otherwise loop back into tun0 via DIRECT (IPCIDR 172.16.0.0/12).
		if address != "" {
			if ap, err := netip.ParseAddrPort(address); err == nil {
				ip := ap.Addr().Unmap()
				if tunPrefix4.Contains(ip) || tunPrefix6.Contains(ip) {
					return errTunLoopback
				}
			}
		}

		var protected bool
		if err := conn.Control(func(fd uintptr) {
			protected = app.MarkSocket(int(fd))
		}); err != nil {
			return err
		}

		if !protected {
			now := time.Now().Unix()
			prev := lastProtectWarn.Load()
			if now-prev >= 10 && lastProtectWarn.CompareAndSwap(prev, now) {
				log.Warnln("[LOOPBACK-GUARD] VpnService.protect failed for %s %s, rejecting unprotected socket", network, address)
			}
			return errProtectFailed
		}

		return nil
	}
}
