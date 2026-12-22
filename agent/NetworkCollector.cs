using System.Management;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Runtime.InteropServices;

namespace AssetFlow.Agent;

/// <summary>
/// 0.3.5: 네트워크 수집. 침입성 0 — 패킷 송신·포트 접속·SNMP 없이 로컬 OS 조회(NIC, WMI 프린터)와
/// 이미 존재하는 ARP 이웃 표(GetIpNetTable2) 읽기만 한다. 각 부분은 독립적으로 try/catch 하며,
/// 전체가 예외면 null(서버가 기존 값 유지)을 돌려주고 짧은 실패 메모를 <c>errors</c>에 추가한다.
/// </summary>
public sealed class NetworkCollector
{
    public const int MaxInterfaces = 8, MaxNeighbors = 512, MaxPrinters = 64;

    public NetworkReport? Collect(List<string> errors)
    {
        try
        {
            var nics = new List<NicInfo>();
            var subnets = new List<(IPAddress Ip, int Prefix)>();
            try { nics = Interfaces(subnets); }
            catch (Exception e) { errors.Add(Peripherals.ErrorNote("network-nic", e)); }
            var neighbors = new List<NeighborInfo>();
            try { neighbors = Neighbors(subnets); }
            catch (Exception e) { errors.Add(Peripherals.ErrorNote("network-arp", e)); }
            var printers = new List<PrinterInfo>();
            try { printers = Printers(); }
            catch (Exception e) { errors.Add(Peripherals.ErrorNote("network-printer", e)); }
            return new NetworkReport(nics, neighbors, printers);
        }
        catch (Exception e) { errors.Add(Peripherals.ErrorNote("network", e)); return null; }
    }

    // ---------- 순수 함수 (SelfTest에서 단위 확인) ----------

    /// <summary>
    /// 가상 NIC 판정. 이름·설명 문자열 기준: Hyper-V(vEthernet), VMware, VirtualBox, TAP/TUN(VPN 어댑터),
    /// WSL, Npcap/Loopback, Bluetooth PAN, Docker 등은 자산의 "실제" 네트워크 위치가 아니므로 제외한다.
    /// (NetworkInterfaceType만으로는 가상 어댑터가 Ethernet으로 보고되어 구분할 수 없어 문자열 기준을 쓴다.)
    /// </summary>
    public static bool IsVirtualNic(string? name, string? description)
    {
        var s = $"{name} {description}";
        foreach (var k in new[] { "vEthernet", "Hyper-V", "VMware", "VirtualBox", "VBox", "TAP-", "TAP Windows", "TUN", "WSL", "Npcap", "Loopback", "Bluetooth", "Docker", "Virtual", "WireGuard", "Wintun", "Pseudo" })
            if (s.Contains(k, StringComparison.OrdinalIgnoreCase)) return true;
        return false;
    }

    /// <summary>MAC 바이트 → 대문자 16진수 12자리(콜론 없음). 6바이트가 아니면 null.</summary>
    public static string? NormalizeMac(byte[]? mac, int length = -1)
    {
        var n = length < 0 ? mac?.Length ?? 0 : length;
        if (mac is null || n != 6 || mac.Length < 6) return null;
        return Convert.ToHexString(mac, 0, 6);
    }

    /// <summary>"30:9c-23.e7a904" 같은 문자열도 정규화 (12자리 hex가 아니면 null).</summary>
    public static string? NormalizeMac(string? text)
    {
        if (string.IsNullOrWhiteSpace(text)) return null;
        if (!text.All(c => Uri.IsHexDigit(c) || c is ':' or '-' or '.')) return null;
        var hex = new string(text.Where(Uri.IsHexDigit).ToArray()).ToUpperInvariant();
        return hex.Length == 12 ? hex : null;
    }

    public static bool IsPrivateIp(IPAddress ip)
    {
        if (ip.AddressFamily != AddressFamily.InterNetwork) return false;
        var b = ip.GetAddressBytes();
        return b[0] == 10 || (b[0] == 172 && b[1] is >= 16 and <= 31) || (b[0] == 192 && b[1] == 168);
    }

    public static bool IsLinkLocal(IPAddress ip) { var b = ip.GetAddressBytes(); return ip.AddressFamily == AddressFamily.InterNetwork && b[0] == 169 && b[1] == 254; }

    /// <summary>멀티캐스트(IPv4 01005E…, IPv6 3333…)·브로드캐스트·전부 0인 MAC.</summary>
    public static bool IsExcludedMac(string mac) =>
        mac.Length != 12 || mac == "FFFFFFFFFFFF" || mac == "000000000000" || mac.StartsWith("01005E", StringComparison.Ordinal) || mac.StartsWith("3333", StringComparison.Ordinal);

    public static bool IsInSubnet(IPAddress ip, IPAddress network, int prefix)
    {
        if (ip.AddressFamily != AddressFamily.InterNetwork || network.AddressFamily != AddressFamily.InterNetwork || prefix is < 0 or > 32) return false;
        var a = ip.GetAddressBytes(); var b = network.GetAddressBytes();
        var mask = prefix == 0 ? 0u : uint.MaxValue << (32 - prefix);
        return ((uint)(a[0] << 24 | a[1] << 16 | a[2] << 8 | a[3]) & mask) == ((uint)(b[0] << 24 | b[1] << 16 | b[2] << 8 | b[3]) & mask);
    }

    /// <summary>ARP 이웃 한 건을 남길지 판정. state는 NlnsXxx 값 이름이며 INCOMPLETE/UNREACHABLE은 제외.</summary>
    public static bool KeepNeighbor(IPAddress ip, string mac, string state, IReadOnlyCollection<IPAddress> selfIps, IReadOnlyCollection<(IPAddress Ip, int Prefix)> subnets)
    {
        if (state is "INCOMPLETE" or "UNREACHABLE" or "") return false;
        if (IsExcludedMac(mac)) return false;
        if (ip.AddressFamily != AddressFamily.InterNetwork) return false;
        var b = ip.GetAddressBytes();
        if (b[0] >= 224) return false; // 224.0.0.0/4 멀티캐스트 + 255.255.255.255 등 상위 대역
        if (IsLinkLocal(ip) || !IsPrivateIp(ip)) return false;
        if (selfIps.Any(s => s.Equals(ip))) return false;
        return subnets.Any(s => IsInSubnet(ip, s.Ip, s.Prefix));
    }

    /// <summary>가상 프린터(PDF/OneNote/XPS/팩스/Send To 등) 판정 — 수집 최소화를 위해 제외한다.</summary>
    public static bool IsVirtualPrinter(string? name, string? driver = null, string? port = null)
    {
        var s = $"{name}|{driver}";
        foreach (var k in new[] { "Microsoft Print to PDF", "OneNote", "XPS", "Fax", "Send To", "PDF", "Snagit", "CutePDF" })
            if (s.Contains(k, StringComparison.OrdinalIgnoreCase)) return true;
        return port is not null && port.StartsWith("PORTPROMPT:", StringComparison.OrdinalIgnoreCase);
    }

    // ---------- 수집 ----------

    static List<NicInfo> Interfaces(List<(IPAddress Ip, int Prefix)> subnets)
    {
        var list = new List<NicInfo>();
        foreach (var n in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (list.Count >= MaxInterfaces) break;
            if (n.OperationalStatus != OperationalStatus.Up || n.NetworkInterfaceType is NetworkInterfaceType.Loopback or NetworkInterfaceType.Tunnel) continue;
            if (IsVirtualNic(n.Name, n.Description)) continue;
            var props = n.GetIPProperties();
            var addr = props.UnicastAddresses.FirstOrDefault(x => x.Address.AddressFamily == AddressFamily.InterNetwork && !IsLinkLocal(x.Address));
            if (addr is null) continue;
            var gw = props.GatewayAddresses.FirstOrDefault(g => g.Address.AddressFamily == AddressFamily.InterNetwork && !g.Address.Equals(IPAddress.Any))?.Address.ToString();
            var dns = props.DnsAddresses.Where(d => d.AddressFamily == AddressFamily.InterNetwork).Select(d => d.ToString()).Take(4).ToList();
            subnets.Add((addr.Address, addr.PrefixLength));
            list.Add(new NicInfo(n.Name, addr.Address.ToString(), addr.PrefixLength, gw, dns.Count == 0 ? null : dns, NormalizeMac(n.GetPhysicalAddress().GetAddressBytes())));
        }
        return list;
    }

    [DllImport("iphlpapi.dll")] static extern int GetIpNetTable2(ushort family, out IntPtr table);
    [DllImport("iphlpapi.dll")] static extern void FreeMibTable(IntPtr memory);

    // MIB_IPNET_ROW2 (x64, 88바이트): SOCKADDR_INET 0, IfIndex 28, Luid 32, PhysAddr[32] 40, Len 72, State 76
    const int RowSize = 88, RowsOffset = 8;
    static readonly string[] StateNames = ["UNREACHABLE", "INCOMPLETE", "PROBE", "DELAY", "STALE", "REACHABLE", "PERMANENT"];

    static List<NeighborInfo> Neighbors(List<(IPAddress Ip, int Prefix)> subnets)
    {
        var result = new List<NeighborInfo>();
        if (subnets.Count == 0) return result;
        var selfIps = subnets.Select(s => s.Ip).ToList();
        var rc = GetIpNetTable2(2 /* AF_INET */, out var table);
        if (rc != 0) throw new System.ComponentModel.Win32Exception(rc);
        try
        {
            var count = Marshal.ReadInt32(table);
            var seen = new HashSet<string>();
            for (var i = 0; i < count && result.Count < MaxNeighbors; i++)
            {
                var row = table + RowsOffset + i * RowSize;
                if (Marshal.ReadInt16(row) != 2) continue; // AF_INET
                var ipBytes = new byte[4]; Marshal.Copy(row + 4, ipBytes, 0, 4);
                var len = Marshal.ReadInt32(row + 72);
                var macBytes = new byte[32]; Marshal.Copy(row + 40, macBytes, 0, 32);
                var stateIdx = Marshal.ReadInt32(row + 76);
                var state = stateIdx >= 0 && stateIdx < StateNames.Length ? StateNames[stateIdx] : "";
                var mac = NormalizeMac(macBytes, len);
                var ip = new IPAddress(ipBytes);
                if (mac is null || !KeepNeighbor(ip, mac, state, selfIps, subnets)) continue;
                if (seen.Add(ip.ToString())) result.Add(new NeighborInfo(ip.ToString(), mac, state));
            }
        }
        finally { FreeMibTable(table); }
        return result;
    }

    static List<PrinterInfo> Printers()
    {
        // TCP/IP 포트 이름 → HostAddress (IP일 때만 PortIp로 사용)
        var portIps = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        try
        {
            using var ps = new ManagementObjectSearcher("SELECT Name,HostAddress FROM Win32_TCPIPPrinterPort");
            foreach (var o in ps.Get().Cast<ManagementBaseObject>())
                if (o["Name"]?.ToString() is { } pn && IPAddress.TryParse(o["HostAddress"]?.ToString()?.Trim(), out var h) && h.AddressFamily == AddressFamily.InterNetwork)
                    portIps[pn] = h.ToString();
        }
        catch { } // 포트 조회 실패 시 PortIp만 비운다
        var list = new List<PrinterInfo>();
        using var s = new ManagementObjectSearcher("SELECT Name,DriverName,PortName,Shared,Network,Default FROM Win32_Printer");
        foreach (var o in s.Get().Cast<ManagementBaseObject>())
        {
            if (list.Count >= MaxPrinters) break;
            var name = o["Name"]?.ToString()?.Trim();
            var driver = o["DriverName"]?.ToString()?.Trim();
            var port = o["PortName"]?.ToString()?.Trim();
            if (string.IsNullOrEmpty(name) || IsVirtualPrinter(name, driver, port)) continue;
            // 최소 수집: 로컬 파일 경로 포트(사용자명 포함 가능)는 보내지 않는다
            if (port is not null && (port.Contains(":\\") || port.StartsWith("FILE:", StringComparison.OrdinalIgnoreCase))) port = null;
            list.Add(new PrinterInfo(name, driver, port, port is not null && portIps.TryGetValue(port, out var ip) ? ip : null,
                Bool(o, "Shared"), Bool(o, "Network"), Bool(o, "Default")));
        }
        return list;
    }

    static bool? Bool(ManagementBaseObject o, string k) => o[k] is null ? null : Convert.ToBoolean(o[k]);
}
