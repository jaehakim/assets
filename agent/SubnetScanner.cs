using System.Net;
using System.Net.Sockets;
using System.Runtime.InteropServices;

namespace AssetFlow.Agent;

/// <summary>서버가 요청한 서브넷 스캔 작업(하트비트 응답의 "scan").</summary>
public sealed record ScanJob(long Id, string Cidr);
/// <summary>ARP에 응답한 호스트. Mac: 12자리 대문자 16진수.</summary>
public sealed record ScanHostInfo(string Ip, string Mac, string? Name);

/// <summary>
/// 0.3.7: 필요할 때만(관리자가 요청했을 때) 실행하는 서브넷 ARP 스캔. 같은 서브넷에 ARP 요청(SendARP)만 보내므로 2계층 통신이라
/// ICMP를 막는 프린터·공유기도 응답하고, 포트 스캔이 아니라 IDS 오탐이 거의 없다. 안전장치:
///  · 이 PC의 실제 NIC가 속한 사설 서브넷(접두어 /22~/30, 최대 1,022대)만 스캔한다 — 서버가 다른 대역을 지시해도 거부한다.
///  · 동시 요청 32개, 전체 4분 제한, 한 번에 한 작업만. 응답한 호스트에 한해 역방향 DNS 이름을 2초 안에 조회한다.
/// </summary>
public static class SubnetScanner
{
    public const int MinPrefix = 22, MaxPrefix = 30, Parallel = 32, NameParallel = 16;
    public static readonly TimeSpan TotalTimeout = TimeSpan.FromMinutes(4), NameTimeout = TimeSpan.FromSeconds(2);

    /// <summary>"192.168.0.0/24" 형식만 받는다. 호스트 비트가 0인 정규화된 대역이어야 한다.</summary>
    public static bool TryParseCidr(string? cidr, out IPAddress network, out int prefix)
    {
        network = IPAddress.None; prefix = 0;
        if (string.IsNullOrWhiteSpace(cidr)) return false;
        var parts = cidr.Trim().Split('/');
        if (parts.Length != 2 || !IPAddress.TryParse(parts[0], out var ip) || ip.AddressFamily != AddressFamily.InterNetwork || parts[0].Count(c => c == '.') != 3) return false;
        if (!int.TryParse(parts[1], out prefix) || prefix is < MinPrefix or > MaxPrefix) return false;
        if (!NetworkCollector.IsPrivateIp(ip)) return false;
        if (ToUint(ip) != (ToUint(ip) & Mask(prefix))) return false; // 호스트 비트가 남아 있으면 정규화되지 않은 대역
        network = ip;
        return true;
    }

    /// <summary>이 PC의 NIC 중 해당 대역에 속한 것이 있어야 스캔을 허용한다. ownIp = 스캔에 쓸 출발 주소.</summary>
    public static bool IsAllowed(string? cidr, IReadOnlyCollection<(IPAddress Ip, int Prefix)> ownSubnets, out IPAddress? ownIp)
    {
        ownIp = null;
        if (!TryParseCidr(cidr, out var network, out var prefix)) return false;
        foreach (var (ip, p) in ownSubnets)
            if (p == prefix && NetworkCollector.IsInSubnet(ip, network, prefix)) { ownIp = ip; return true; }
        return false;
    }

    /// <summary>네트워크·브로드캐스트 주소와 제외 주소(자기 자신)를 뺀 스캔 대상.</summary>
    public static List<IPAddress> Hosts(IPAddress network, int prefix, IReadOnlyCollection<IPAddress>? exclude = null)
    {
        var start = ToUint(network); var count = 1u << (32 - prefix);
        var list = new List<IPAddress>((int)Math.Min(count, 1024));
        for (var i = 1u; i < count - 1; i++)
        {
            var ip = FromUint(start + i);
            if (exclude is null || !exclude.Any(e => e.Equals(ip))) list.Add(ip);
        }
        return list;
    }

    static uint Mask(int prefix) => prefix == 0 ? 0u : uint.MaxValue << (32 - prefix);
    static uint ToUint(IPAddress ip) { var b = ip.GetAddressBytes(); return (uint)(b[0] << 24 | b[1] << 16 | b[2] << 8 | b[3]); }
    static IPAddress FromUint(uint v) => new([(byte)(v >> 24), (byte)(v >> 16), (byte)(v >> 8), (byte)v]);

    [DllImport("iphlpapi.dll", ExactSpelling = true)] static extern int SendARP(uint destIp, uint srcIp, byte[] mac, ref uint macLen);

    /// <summary>실제 ARP 요청 한 건. 응답하면 MAC(12자리 16진수), 없으면 null.</summary>
    public static string? SendArpMac(IPAddress dest, IPAddress src)
    {
        if (!OperatingSystem.IsWindows()) return null;
        var mac = new byte[8]; uint len = 8;
        // SendARP 는 네트워크 바이트 순서(메모리 순서)의 uint 를 받는다.
        var rc = SendARP(BitConverter.ToUInt32(dest.GetAddressBytes(), 0), BitConverter.ToUInt32(src.GetAddressBytes(), 0), mac, ref len);
        return rc == 0 && len >= 6 ? Convert.ToHexString(mac, 0, 6) : null;
    }

    /// <param name="arp">테스트용으로 바꿀 수 있는 ARP 함수(대상 IP, 출발 IP → MAC).</param>
    /// <param name="resolveName">테스트용 역방향 DNS 함수.</param>
    public static async Task<List<ScanHostInfo>> ScanAsync(string cidr, IPAddress ownIp, IReadOnlyCollection<IPAddress> selfIps,
        CancellationToken ct, Func<IPAddress, IPAddress, string?>? arp = null, Func<IPAddress, CancellationToken, Task<string?>>? resolveName = null)
    {
        if (!TryParseCidr(cidr, out var network, out var prefix)) throw new ArgumentException("스캔할 수 없는 대역: " + cidr);
        arp ??= SendArpMac; resolveName ??= ResolveNameAsync;
        using var limit = CancellationTokenSource.CreateLinkedTokenSource(ct); limit.CancelAfter(TotalTimeout);
        var found = new System.Collections.Concurrent.ConcurrentDictionary<string, string>(); // ip -> mac
        using var gate = new SemaphoreSlim(Parallel);
        var tasks = Hosts(network, prefix, selfIps).Select(async ip =>
        {
            await gate.WaitAsync(limit.Token);
            try
            {
                if (limit.IsCancellationRequested) return;
                var mac = await Task.Run(() => arp(ip, ownIp), limit.Token);
                var norm = NetworkCollector.NormalizeMac(mac);
                if (norm is not null && !NetworkCollector.IsExcludedMac(norm)) found[ip.ToString()] = norm;
            }
            finally { gate.Release(); }
        }).ToList();
        try { await Task.WhenAll(tasks); }
        catch (OperationCanceledException) when (limit.IsCancellationRequested && !ct.IsCancellationRequested) { /* 전체 시간 제한: 지금까지 찾은 것만 보고 */ }
        ct.ThrowIfCancellationRequested();

        var names = new System.Collections.Concurrent.ConcurrentDictionary<string, string?>();
        using var nameGate = new SemaphoreSlim(NameParallel);
        await Task.WhenAll(found.Keys.Select(async ip =>
        {
            await nameGate.WaitAsync(ct);
            try { names[ip] = await resolveName(IPAddress.Parse(ip), ct); } catch (Exception e) when (e is not OperationCanceledException) { names[ip] = null; }
            finally { nameGate.Release(); }
        }));
        return found.OrderBy(kv => ToUint(IPAddress.Parse(kv.Key))).Select(kv => new ScanHostInfo(kv.Key, kv.Value, names.GetValueOrDefault(kv.Key))).ToList();
    }

    /// <summary>역방향 DNS. 2초 안에 못 얻거나 IP 그대로면 null.</summary>
    public static async Task<string?> ResolveNameAsync(IPAddress ip, CancellationToken ct)
    {
        var lookup = Dns.GetHostEntryAsync(ip);
        var done = await Task.WhenAny(lookup, Task.Delay(NameTimeout, ct));
        if (done != lookup || lookup.IsFaulted) return null;
        var name = lookup.Result.HostName?.Trim();
        return string.IsNullOrEmpty(name) || name == ip.ToString() ? null : (name.Length > 255 ? name[..255] : name);
    }

    /// <summary>`AssetFlow.Agent.exe --scan 192.168.0.0/24`: 서버와 통신하지 않고 이 PC의 서브넷을 스캔해 표준 출력으로 보여 준다(진단용).
    /// 서버 요청 때와 같은 안전장치(이 PC의 NIC가 속한 사설 대역 /22~/30만)가 적용된다. WinExe 라 결과는 파이프(| Out-String)로 받아야 보인다.</summary>
    public static int RunLocalDiagnostic(string? cidr)
    {
        var subnets = new List<(IPAddress Ip, int Prefix)>();
        var report = new NetworkCollector().Collect(new List<string>());
        foreach (var n in report?.Interfaces ?? []) if (IPAddress.TryParse(n.Ip, out var ip) && n.PrefixLength is { } p) subnets.Add((ip, p));
        if (cidr is null || !IsAllowed(cidr, subnets, out var own))
        {
            Console.WriteLine("usage: AssetFlow.Agent.exe --scan <CIDR>   (CIDR must be this PC's own private subnet, /22-/30)");
            Console.WriteLine("this PC: " + string.Join(", ", subnets.Select(s => $"{s.Ip}/{s.Prefix}")));
            return 2;
        }
        var watch = System.Diagnostics.Stopwatch.StartNew();
        var hosts = ScanAsync(cidr, own!, subnets.Select(s => s.Ip).ToList(), CancellationToken.None).GetAwaiter().GetResult();
        Console.WriteLine($"scan {cidr}: {hosts.Count} hosts answered in {watch.Elapsed.TotalSeconds:N1}s");
        foreach (var h in hosts) Console.WriteLine($"{h.Ip,-16} {h.Mac}  {h.Name}");
        return 0;
    }
}
