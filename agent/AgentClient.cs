using System.Net;
using System.Net.Http.Headers;
using System.Net.Http.Json;
using System.Security.Cryptography;
using System.Text;

namespace AssetFlow.Agent;

public sealed class AgentClient
{
    public static string Version => typeof(AgentClient).Assembly.GetName().Version!.ToString(3);
    private readonly HttpClient http;
    private readonly AgentState state;
    private readonly ILogger<AgentCommunicationHandler> communication;

    public AgentClient(HttpClient http, AgentState state, ILogger<AgentCommunicationHandler> communication)
    {
        this.http = http;
        this.state = state;
        this.communication = communication;
        http.Timeout = TimeSpan.FromMinutes(5);
    }

    public async Task EnsureRegistered(CancellationToken ct)
    {
        if (!string.IsNullOrWhiteSpace(state.Options.DeviceToken)) return;
        var registrationToken = (state.Options.RegistrationToken ?? "").Trim();
        if (string.IsNullOrWhiteSpace(registrationToken) || registrationToken == "change-me")
            throw new InvalidOperationException("Registration token is missing or is the placeholder. Update C:\\ProgramData\\AssetFlow\\agent.json or ASSETFLOW_REGISTRATION_TOKEN.");

        var key = Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes($"{Environment.MachineName}|{GetMachineGuid()}")));
        using var req = new HttpRequestMessage(HttpMethod.Post, $"{state.Options.ApiUrl.Trim().TrimEnd('/')}/api/v1/agents/register");
        req.Headers.Add("X-Registration-Token", registrationToken);
        req.Content = JsonContent.Create(new { agentKey = key, hostname = Environment.MachineName, version = Version });
        using var res = await http.SendAsync(req, ct);
        if (res.StatusCode == HttpStatusCode.Unauthorized)
            throw new InvalidOperationException("Server rejected the registration token (HTTP 401). Set RegistrationToken in C:\\ProgramData\\AssetFlow\\agent.json to the server AGENT_REGISTRATION_TOKEN, then restart AssetFlowAgent.");
        res.EnsureSuccessStatusCode();
        var value = await res.Content.ReadFromJsonAsync<Registered>(cancellationToken: ct) ?? throw new InvalidOperationException("Empty registration response");
        // CR-005: the registration token is no longer needed once a device token exists.
        state.Save(state.Options with { RegistrationToken = null, DeviceToken = value.DeviceToken, AgentId = value.AgentId });
    }

    public async Task SendInventory(Inventory data, CancellationToken ct)
    {
        await Send("inventory", data, ct);
        communication.LogInformation("INVENTORY_ACK disks={Disks} software={Software} peripherals={Peripherals} usb={Usb} errors={Errors}",
            data.Disks.Count, data.Software.Count, data.Peripherals?.Count.ToString() ?? "failed", data.UsbDevices?.Count.ToString() ?? "failed",
            data.CollectionErrors is null ? "-" : string.Join(" | ", data.CollectionErrors));
    }
    /// <summary>0.3.0: the response may carry an approved removal ({"uninstall":{"approved":true,"requestId":7}}).</summary>
    public async Task<HeartbeatResult> Heartbeat(CancellationToken ct)
    {
        using var req = Authorized(HttpMethod.Post, "heartbeat");
        req.Content = JsonContent.Create(new { version = Version });
        using var res = await http.SendAsync(req, ct);
        res.EnsureSuccessStatusCode();
        return HeartbeatResult.Parse(await res.Content.ReadAsStringAsync(ct));
    }

    public async Task<long?> RequestUninstall(string? reason, string? requestedBy, CancellationToken ct)
    {
        using var req = Authorized(HttpMethod.Post, "uninstall/request");
        req.Content = JsonContent.Create(new { reason, requestedBy });
        using var res = await http.SendAsync(req, ct);
        res.EnsureSuccessStatusCode();
        using var doc = System.Text.Json.JsonDocument.Parse(await res.Content.ReadAsStringAsync(ct));
        return doc.RootElement.TryGetProperty("requestId", out var id) && id.TryGetInt64(out var v) ? v : null;
    }

    /// <summary>0.3.1: pre-/post-install check results (update, clean install, repair).</summary>
    public Task SendInstallReport(InstallReport report, CancellationToken ct) => Send("install-report", report, ct);

    public async Task CompleteUninstall(long? requestId, string method, CancellationToken ct) =>
        await Send("uninstall/complete", new { requestId, method }, ct);

    /// <summary>0.3.7: 서브넷 ARP 스캔 결과 보고. error 가 있으면 실패로 기록된다.</summary>
    public async Task ReportScan(long scanId, List<NicInfo> interfaces, List<ScanHostInfo> hosts, string? error, CancellationToken ct) =>
        await Send("network-scan", new { scanId, error, interfaces, hosts = hosts.Select(h => new { ip = h.Ip, mac = h.Mac, name = h.Name }) }, ct);

    public async Task<AgentRelease?> LatestRelease(CancellationToken ct)
    {
        using var req = Authorized(HttpMethod.Get, "updates/latest");
        using var res = await http.SendAsync(req, ct);
        if (res.StatusCode == HttpStatusCode.NoContent) return null;
        res.EnsureSuccessStatusCode();
        return await res.Content.ReadFromJsonAsync<AgentRelease>(cancellationToken: ct);
    }

    public async Task DownloadRelease(string version, string target, CancellationToken ct)
    {
        using var req = Authorized(HttpMethod.Get, $"updates/{Uri.EscapeDataString(version)}/download");
        using var res = await http.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, ct);
        res.EnsureSuccessStatusCode();
        await using var input = await res.Content.ReadAsStreamAsync(ct);
        await using var output = new FileStream(target, FileMode.Create, FileAccess.Write, FileShare.None);
        await input.CopyToAsync(output, ct);
        communication.LogInformation("DOWNLOAD_COMPLETE version={Version} bytes={Bytes}", version, output.Position);
    }

    private HttpRequestMessage Authorized(HttpMethod method, string path)
    {
        var req = new HttpRequestMessage(method, $"{state.Options.ApiUrl.Trim().TrimEnd('/')}/api/v1/agents/{path}");
        req.Headers.Authorization = new AuthenticationHeaderValue("Bearer", state.Options.DeviceToken);
        return req;
    }

    private async Task Send(string path, object value, CancellationToken ct)
    {
        using var req = Authorized(HttpMethod.Post, path);
        req.Content = JsonContent.Create(value);
        using var res = await http.SendAsync(req, ct);
        res.EnsureSuccessStatusCode();
    }

    private static string GetMachineGuid()
    {
        using var key = Microsoft.Win32.Registry.LocalMachine.OpenSubKey(@"SOFTWARE\Microsoft\Cryptography");
        return key?.GetValue("MachineGuid")?.ToString() ?? Environment.MachineName;
    }

    private sealed record Registered(string AgentId, string DeviceToken);
}

public sealed record AgentRelease(string Version, string Sha256, long Size, string DownloadUrl);

