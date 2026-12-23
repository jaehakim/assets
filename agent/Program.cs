using AssetFlow.Agent;

internal static class Program
{
    // WinForms requires STA, including when launched by the service.
    [STAThread]
    private static int Main(string[] args)
    {
        if (args.Any(x => x.Equals("--version", StringComparison.OrdinalIgnoreCase))) { Console.WriteLine(AgentClient.Version); return 0; }
        if (args.Any(x => x.Equals("--selftest", StringComparison.OrdinalIgnoreCase))) { return SelfTest.Run().GetAwaiter().GetResult(); }
        var scanAt = Array.FindIndex(args, x => x.Equals("--scan", StringComparison.OrdinalIgnoreCase));
        if (scanAt >= 0) { return SubnetScanner.RunLocalDiagnostic(scanAt + 1 < args.Length ? args[scanAt + 1] : null); } // 0.3.7: 서버 통신 없는 로컬 진단(이 PC의 서브넷만)
        if (args.Any(x => x.Equals("--tray", StringComparison.OrdinalIgnoreCase)))
        {
            try
            {
                ApplicationConfiguration.Initialize();
                Application.ThreadException += (_, e) => TrayApplication.LogError(e.Exception);
                TrayApplication.Run();
            }
            catch (Exception error) { TrayApplication.LogError(error); }
            return 0;
        }

        TrayApplication.EnsureStartupRegistration();
        var builder = Host.CreateApplicationBuilder(args);
        builder.Logging.AddProvider(new DailyFileLoggerProvider(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.CommonApplicationData), "AssetFlow", "logs")));
        builder.Services.AddWindowsService(o => o.ServiceName = "AssetFlowAgent");
        builder.Services.AddTransient<AgentCommunicationHandler>();
        builder.Services.AddHttpClient<AgentClient>().AddHttpMessageHandler<AgentCommunicationHandler>();
        builder.Services.AddSingleton<AgentState>();
        builder.Services.AddSingleton<AgentHealth>();
        builder.Services.AddHostedService<AgentHealthService>();
        builder.Services.AddSingleton<InventoryCollector>();
        builder.Services.AddSingleton<UpdateService>();
        builder.Services.AddSingleton<ScanService>(); // 0.3.7: 관리자가 요청한 서브넷 ARP 스캔
        // 0.3.0: removal protection + approved removal (heartbeat approval or offline code)
        builder.Services.AddSingleton<UninstallService>();
        builder.Services.AddHostedService(sp => sp.GetRequiredService<UninstallService>());
        // Begin session monitoring before inventory collection can block on WMI.
        builder.Services.AddHostedService<TraySessionService>();
        builder.Services.AddHostedService<Worker>();
        builder.Build().Run();
        return 0;
    }
}
