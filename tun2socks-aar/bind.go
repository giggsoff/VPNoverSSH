// Package tun2socksaar exists solely to pin the tun2socks engine package as a
// direct module dependency so that `gomobile bind` (see build.sh) can resolve
// and bind it into app/libs/tun2socks.aar.
//
// Nothing here is compiled into the app — the AAR is produced from the imported
// engine package directly. See README.md.
package tun2socksaar

import _ "github.com/xjasonlyu/tun2socks/v2/engine"
