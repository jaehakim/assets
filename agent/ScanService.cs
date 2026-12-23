using System.Net;

namespace AssetFlow.Agent;

/// <summary>하트비트가 넘긴 스캔 작업을 한 번에 하나씩 실행하고 결과(또는 실패 사유)를 서버에 보고한다.</summary>
public sealed class ScanService(AgentClient client, ILogger<ScanService> log)
{
    int running;

    public void Start(ScanJob job, CancellationToken ct)
    {
        if (Interlocked.Exchange(ref running, 1) == 1) { log.LogWarning("Scan {Id} ignored: another scan is running", job.Id); return; }
        _ = Task.Run(async () => { try { await Run(job, ct); } finally { Interlocked.Exchange(ref running, 0); } }, ct);
    }

    async Task Run(ScanJob job, CancellationToken ct)
    {
        List<NicInfo> nics = []; List<ScanHostInfo> hosts = []; string? error = null;
        try
        {
            var subnets = new List<(IPAddress Ip, int Prefix)>();
            var errors = new List<string>();
            var report = new NetworkCollector().Collect(errors);
            nics = report?.Interfaces ?? [];
            foreach (var n in nics) if (IPAddress.TryParse(n.Ip, out var ip) && n.PrefixLength is { } p) subnets.Add((ip, p));
            if (!SubnetScanner.IsAllowed(job.Cidr, subnets, out var own)) error = "이 PC의 네트워크 대역이 아니어서 스캔하지 않았습니다";
            else
            {
                log.LogWarning("Subnet scan {Id} started: {Cidr} (admin requested)", job.Id, job.Cidr);
                hosts = await SubnetScanner.ScanAsync(job.Cidr, own!, subnets.Select(s => s.Ip).ToList(), ct);
                log.LogWarning("Subnet scan {Id} finished: {Count} hosts answered", job.Id, hosts.Count);
            }
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { return; }
        catch (Exception e) { error = "스캔 실패: " + e.GetType().Name; log.LogError(e, "Subnet scan {Id} failed", job.Id); }
        try { await client.ReportScan(job.Id, nics, hosts, error, ct); }
        catch (Exception e) when (e is not OperationCanceledException) { log.LogWarning(e, "Scan {Id} result could not be reported (the server expires it)", job.Id); }
    }
}
