namespace AssetFlow.Agent;

/// <summary>0.3.6: 도메인 변경(itassets.ejudata.co.kr → it.ejudata.co.kr). 이미 설치된 Agent가 agent.json 에 저장한 구 주소를 신 주소로 옮긴다. 호스트만 치환하고 경로·포트는 유지한다.</summary>
internal static class ApiUrlMigration
{
    public const string OldHost = "itassets.ejudata.co.kr";
    public const string NewHost = "it.ejudata.co.kr";

    public static string? Migrate(string? url)
    {
        if (string.IsNullOrWhiteSpace(url)) return url;
        if (!Uri.TryCreate(url.Trim(), UriKind.Absolute, out var u)
            || !u.Host.Equals(OldHost, StringComparison.OrdinalIgnoreCase)) return url;
        return new UriBuilder(u) { Host = NewHost }.Uri.ToString().TrimEnd('/');
    }
}
