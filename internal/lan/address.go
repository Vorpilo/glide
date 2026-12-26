// Package lan serves the phone page and its connection on the local network.
package lan

import (
	"cmp"
	"errors"
	"fmt"
	"net/netip"
	"slices"
	"strings"
	"unsafe"

	"golang.org/x/sys/windows"
)

// Address is one way a phone may reach this PC.
type Address struct {
	IP      string `json:"ip"`
	Network string `json:"network"` // what Windows calls the connection
	WiFi    bool   `json:"wifi"`

	rank int
}

// Adapters that only reach software on this PC, never a phone.
var virtualAdapters = []string{"hyper-v", "vmware", "virtualbox", "wsl", "tap-", "tunnel", "vpn", "loopback"}

// Addresses lists the local IPv4 addresses of this PC, the most likely first.
func Addresses() ([]Address, error) {
	adapters, err := adapterList()
	if err != nil {
		return nil, fmt.Errorf("list network adapters: %w", err)
	}
	var found []Address
	for a := adapters; a != nil; a = a.Next {
		wifi := a.IfType == windows.IF_TYPE_IEEE80211
		if a.OperStatus != windows.IfOperStatusUp || (!wifi && a.IfType != windows.IF_TYPE_ETHERNET_CSMACD) {
			continue
		}
		about := strings.ToLower(windows.UTF16PtrToString(a.Description))
		if slices.ContainsFunc(virtualAdapters, func(name string) bool { return strings.Contains(about, name) }) {
			continue
		}
		rank := int(a.Ipv4Metric)
		if a.FirstGatewayAddress == nil {
			rank += 1 << 20 // no router, such as the hotspot of this PC
		}
		for u := a.FirstUnicastAddress; u != nil; u = u.Next {
			ip, ok := netip.AddrFromSlice(u.Address.IP().To4())
			if ok && ip.IsPrivate() {
				found = append(found, Address{IP: ip.String(), Network: windows.UTF16PtrToString(a.FriendlyName), WiFi: wifi, rank: rank})
			}
		}
	}
	slices.SortStableFunc(found, func(a, b Address) int { return cmp.Compare(a.rank, b.rank) })
	return found, nil
}

func adapterList() (*windows.IpAdapterAddresses, error) {
	const flags = windows.GAA_FLAG_INCLUDE_GATEWAYS | windows.GAA_FLAG_SKIP_ANYCAST |
		windows.GAA_FLAG_SKIP_MULTICAST | windows.GAA_FLAG_SKIP_DNS_SERVER
	size := uint32(16 << 10)
	for {
		// Counting in structs keeps the buffer aligned for them.
		buffer := make([]windows.IpAdapterAddresses, size/uint32(unsafe.Sizeof(windows.IpAdapterAddresses{}))+1)
		err := windows.GetAdaptersAddresses(windows.AF_INET, flags, 0, &buffer[0], &size)
		switch {
		case err == nil:
			return &buffer[0], nil
		case errors.Is(err, windows.ERROR_NO_DATA):
			return nil, nil
		case !errors.Is(err, windows.ERROR_BUFFER_OVERFLOW):
			return nil, err
		}
	}
}
