using System.Net.Http.Json;
using System.Text.Json;

namespace AssetFlow.Agent;

/// <summary>
/// 설치 전·빌드 검증용 자가 진단 (--selftest). 서버 통신·레지스트리·ProgramData를 변경하지 않고
/// 수집기(WMI/USB/주변기기), JSON 직렬화·역직렬화, 호스트 DI 구성을 실행해 트리밍/슬림 빌드의 리플렉션 문제를 잡는다.
/// 종료 코드 0 = 모두 통과, 1 = 하나 이상 실패.
/// </summary>
internal static class SelfTest
{
    public static async Task<int> Run()
    {
        var failed = 0;
        void Step(string name, Func<string> body)
        {
            try { Console.WriteLine($"PASS {name}: {body()}"); }
            catch (Exception e) { failed++; Console.WriteLine($"FAIL {name}: {e.GetType().Name}: {e.Message}"); }
        }
        Console.WriteLine($"AssetFlow Agent {AgentClient.Version} selftest");
        Inventory? inventory = null;
        try { inventory = await new InventoryCollector().CollectAsync(); Console.WriteLine($"PASS collect: host={inventory.Hostname} os={inventory.OsName}"); }
        catch (Exception e) { failed++; Console.WriteLine($"FAIL collect: {e.GetType().Name}: {e.Message}"); }
        if (inventory is not null)
            Step("serialize", () =>
            {
                var json = JsonContent.Create(inventory).ReadAsStringAsync().GetAwaiter().GetResult();
                // 빌드 간 수집 결과 비교용: ASSETFLOW_SELFTEST_DUMP=<경로> 이면 JSON을 파일로 저장
                if (Environment.GetEnvironmentVariable("ASSETFLOW_SELFTEST_DUMP") is { Length: > 0 } dump) File.WriteAllText(dump, json);
                return $"{json.Length:N0} chars";
            });
        // 트리밍·슬림 빌드에서 WMI가 조용히 빈 값을 돌려주는 문제를 잡는다 (수집기는 예외를 삼키므로 직접 조회)
        Step("wmi", () =>
        {
            using var searcher = new System.Management.ManagementObjectSearcher("SELECT Caption, Version FROM Win32_OperatingSystem");
            foreach (System.Management.ManagementObject o in searcher.Get()) return $"{o["Caption"]} {o["Version"]}";
            throw new InvalidOperationException("no rows");
        });
        if (inventory is not null)
            Step("data", () =>
            {
                var missing = new List<string>();
                if (string.IsNullOrEmpty(inventory.CpuName)) missing.Add("cpu");
                if (inventory.MemoryBytes is null or 0) missing.Add("memory");
                if (string.IsNullOrEmpty(inventory.Manufacturer)) missing.Add("manufacturer");
                if (inventory.CollectionErrors is { Count: > 0 } errs) missing.AddRange(errs);
                return missing.Count == 0 ? "필수 수집 항목 확인" : throw new InvalidOperationException("수집 누락: " + string.Join(", ", missing));
            });
        // 네트워크: NIC가 0이면 슬림 빌드에서 P/Invoke·NetworkInformation이 조용히 빈 것으로 본다. 이웃/프린터는 0건도 PASS
        Step("network", () =>
        {
            var errs = new List<string>();
            var net = new NetworkCollector().Collect(errs) ?? throw new InvalidOperationException("null " + string.Join(", ", errs));
            if (net.Interfaces.Count == 0) throw new InvalidOperationException("NIC 0건 " + string.Join(", ", errs));
            return $"NIC={net.Interfaces.Count} 이웃={net.Neighbors.Count} 프린터={net.Printers.Count}" + (errs.Count > 0 ? " 오류=" + string.Join(", ", errs) : "");
        });
        Step("network-rules", () =>
        {
            Func<string, System.Net.IPAddress> ip = System.Net.IPAddress.Parse; var self = new List<System.Net.IPAddress> { ip("192.168.0.5") };
            var sub = new List<(System.Net.IPAddress, int)> { (ip("192.168.0.5"), 24) };
            void Check(bool cond, string what) { if (!cond) throw new InvalidOperationException(what); }
            Check(NetworkCollector.KeepNeighbor(ip("192.168.0.9"), "309C23E7A904", "REACHABLE", self, sub), "정상 이웃 제외됨");
            Check(!NetworkCollector.KeepNeighbor(ip("192.168.0.9"), "01005E000001", "STALE", self, sub), "멀티캐스트 MAC");
            Check(!NetworkCollector.KeepNeighbor(ip("192.168.0.9"), "FFFFFFFFFFFF", "STALE", self, sub), "브로드캐스트 MAC");
            Check(!NetworkCollector.KeepNeighbor(ip("169.254.1.1"), "309C23E7A904", "STALE", self, sub), "169.254");
            Check(!NetworkCollector.KeepNeighbor(ip("8.8.8.8"), "309C23E7A904", "STALE", self, sub), "공인 IP");
            Check(!NetworkCollector.KeepNeighbor(ip("224.0.0.22"), "309C23E7A904", "STALE", self, sub), "224/4");
            Check(!NetworkCollector.KeepNeighbor(ip("192.168.0.5"), "309C23E7A904", "STALE", self, sub), "자기 IP");
            Check(!NetworkCollector.KeepNeighbor(ip("192.168.0.9"), "309C23E7A904", "INCOMPLETE", self, sub), "INCOMPLETE");
            Check(!NetworkCollector.KeepNeighbor(ip("192.168.1.9"), "309C23E7A904", "STALE", self, sub), "다른 서브넷");
            Check(NetworkCollector.NormalizeMac("30:9c-23.e7a904") == "309C23E7A904", "MAC 정규화");
            Check(NetworkCollector.NormalizeMac(new byte[] { 0x30, 0x9C, 0x23, 0xE7, 0xA9, 0x04 }) == "309C23E7A904", "MAC 바이트");
            Check(NetworkCollector.IsVirtualPrinter("Microsoft Print to PDF") && NetworkCollector.IsVirtualPrinter("OneNote (Desktop)") && !NetworkCollector.IsVirtualPrinter("HP LaserJet 400"), "가상 프린터");
            Check(NetworkCollector.IsVirtualNic("vEthernet (WSL)", "Hyper-V Virtual Ethernet Adapter") && !NetworkCollector.IsVirtualNic("Ethernet", "Intel(R) I219-V"), "가상 NIC");
            return "규칙 확인";
        });
        Step("deserialize", () =>
        {
            var r = JsonSerializer.Deserialize<AgentRelease>("""{"version":"9.9.9","sha256":"AB","size":1,"downloadUrl":"x"}""", new JsonSerializerOptions(JsonSerializerDefaults.Web));
            return r?.Version ?? throw new InvalidOperationException("null");
        });
        // 자동 업데이트 도우미(cmd)와 같은 판정(findstr /l /x)으로 시작 마커를 읽을 수 있어야 한다 (0.3.1~0.3.3 롤백 버그 회귀 방지)
        Step("update-marker", () =>
        {
            var f = Path.Combine(Path.GetTempPath(), "assetflow-marker-" + Guid.NewGuid().ToString("N") + ".txt");
            try
            {
                File.WriteAllText(f, UpdateService.StartedMarkerContent(AgentClient.Version));
                using var p = System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo("cmd.exe", $"/c findstr /l /x /c:\"{AgentClient.Version}\" \"{f}\" >nul 2>&1") { CreateNoWindow = true, UseShellExecute = false })!;
                p.WaitForExit(10000);
                return p.ExitCode == 0 ? "findstr /x 일치" : throw new InvalidOperationException("업데이트 도우미가 시작 마커를 인식하지 못함(롤백됨)");
            }
            finally { try { File.Delete(f); } catch { } }
        });
        Step("host", () => { using var host = Host.CreateApplicationBuilder([]).Build(); return "DI ok"; });
        Console.WriteLine(failed == 0 ? "RESULT PASS" : $"RESULT FAIL ({failed})");
        return failed == 0 ? 0 : 1;
    }
}
