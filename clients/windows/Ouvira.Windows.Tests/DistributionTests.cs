using System.Diagnostics;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using Ouvira.Windows.Core;

internal static class DistributionTests
{
    public static async Task RunAsync(Func<string, Func<Task>, Task> run, Action<bool, string> assert)
    {
        await run("Distribuição 1.0.0: versão, modo visitante/conta e resumo acessível de privacidade", () =>
        {
            assert(OuviraVersionInfo.Current == "1.0.0", $"Esperada versão 1.0.0, obtida {OuviraVersionInfo.Current}.");
            assert(OuviraVersionInfo.WindowTitle.Contains("1.0.0", StringComparison.Ordinal), "Título da janela deve incluir 1.0.0.");
            assert(OuviraVersionInfo.BrandSubtitle.Contains("1.0.0", StringComparison.Ordinal), "Subtítulo deve incluir 1.0.0.");
            assert(OuviraVersionInfo.ReadyFooter.Contains("1.0.0", StringComparison.Ordinal), "Rodapé deve incluir 1.0.0.");
            assert(OuviraVersionInfo.MusicBrainzUserAgent == "Ouvira/1.0.0 (https://github.com/RafaelADSdev/Ouvira)",
                $"User-Agent incorreto: {OuviraVersionInfo.MusicBrainzUserAgent}.");

            var guestBadge = OuviraVersionInfo.FormatModeBadge(false, false, null, null);
            var signedOutBadge = OuviraVersionInfo.FormatModeBadge(true, false, null, null);
            var accountBadge = OuviraVersionInfo.FormatModeBadge(true, true, "ana@exemplo.local", null);
            var profileBadge = OuviraVersionInfo.FormatModeBadge(true, true, "ana@exemplo.local", "Casa");

            assert(guestBadge.Contains("visitante offline", StringComparison.OrdinalIgnoreCase), $"Badge visitante inválido: {guestBadge}");
            assert(signedOutBadge.Contains("desconectada", StringComparison.OrdinalIgnoreCase), $"Badge desconectado inválido: {signedOutBadge}");
            assert(accountBadge.Contains("ana@exemplo.local", StringComparison.Ordinal), $"Badge conta inválido: {accountBadge}");
            assert(profileBadge.Contains("Casa", StringComparison.Ordinal), $"Badge perfil inválido: {profileBadge}");

            var aboutGuest = OuviraVersionInfo.FormatAboutAndPrivacy(false, false, null, null, protectedScope: true);
            assert(aboutGuest.Contains("1.0.0", StringComparison.Ordinal), "Resumo deve exibir versão 1.0.0.");
            assert(aboutGuest.Contains("visitante offline", StringComparison.OrdinalIgnoreCase), "Resumo deve indicar modo visitante.");
            assert(aboutGuest.Contains("%LOCALAPPDATA%\\Ouvira", StringComparison.OrdinalIgnoreCase), "Resumo deve indicar pasta de dados locais.");
            assert(aboutGuest.Contains("preservados", StringComparison.OrdinalIgnoreCase), "Resumo deve informar preservação ao desinstalar.");
            assert(aboutGuest.Contains("memória", StringComparison.OrdinalIgnoreCase), "Resumo deve informar sessão somente em memória.");
            assert(aboutGuest.Contains("Ativado", StringComparison.Ordinal), "Resumo deve refletir Perfil protegido ativado.");
            assert(aboutGuest.Contains("portátil", StringComparison.OrdinalIgnoreCase), "Resumo deve mencionar opção portátil.");
            return Task.CompletedTask;
        });

        await run("Instalador 1.0.0 (raiz isolada): instalação, atalhos, upgrade seguro, falha de checksum, guardas e desinstalação preservando dados", async () =>
        {
            if (!OperatingSystem.IsWindows()) return;

            var scriptsDir = FindScriptsDirectory();
            var installScript = Path.Combine(scriptsDir, "install-ouvira.ps1");
            var uninstallScript = Path.Combine(scriptsDir, "uninstall-ouvira.ps1");
            assert(File.Exists(installScript) && File.Exists(uninstallScript),
                $"Scripts do instalador não encontrados em {scriptsDir}.");

            var tempRoot = Path.Combine(Path.GetTempPath(), $"ouvira-installer-test-{Guid.NewGuid():N}");
            var payloadV09 = Path.Combine(tempRoot, "payload-0.9.9");
            var payloadV10 = Path.Combine(tempRoot, "payload-1.0.0");
            var payloadCorrupt = Path.Combine(tempRoot, "payload-corrupt");
            var installRoot = Path.Combine(tempRoot, "Programs", "Ouvira");
            var dataRoot = Path.Combine(tempRoot, "UserData", "Ouvira");
            var desktopDir = Path.Combine(tempRoot, "Desktop");
            var startMenuDir = Path.Combine(tempRoot, "StartMenu", "Ouvira");

            try
            {
                Directory.CreateDirectory(dataRoot);
                var stateFile = Path.Combine(dataRoot, "windows-state.json");
                var replayFile = Path.Combine(dataRoot, "replay-stats.json");
                var offlineFile = Path.Combine(dataRoot, "offline-copies", "guest", "track.bin");
                Directory.CreateDirectory(Path.GetDirectoryName(offlineFile)!);
                await File.WriteAllTextAsync(stateFile, "{\"queue\":[\"faixa-a\"]}");
                await File.WriteAllTextAsync(replayFile, "{\"entries\":3}");
                await File.WriteAllBytesAsync(offlineFile, [1, 2, 3, 4, 5]);

                // 1) Instalação inicial simulada (0.9.9) com arquivo extra que deve ser limpo no upgrade.
                WriteFakePayload(payloadV09, "0.9.9", "framework-dependent", "BIN-0.9.9", includeStaleFile: true);
                var other = Path.Combine(Path.GetDirectoryName(installRoot)!, "unrelated");
                Directory.CreateDirectory(other);
                var sentinel = Path.Combine(other, "nota.txt");
                await File.WriteAllTextAsync(sentinel, "preservar");
                var refusal = await RunPowerShellAsync(installScript,
                    $"-PayloadDir \"{payloadV09}\" -InstallRoot \"{other}\" -DataRoot \"{dataRoot}\" -SkipShortcuts -SkipRegistry -SkipRuntimeCheck -SkipRunningProcessCheck");
                assert(refusal.ExitCode != 0 && await File.ReadAllTextAsync(sentinel) == "preservar", "Pasta alheia deve ser preservada.");
                var res1 = await RunPowerShellAsync(installScript,
                    $"-PayloadDir \"{payloadV09}\" -InstallRoot \"{installRoot}\" -DataRoot \"{dataRoot}\" -DesktopShortcutDir \"{desktopDir}\" -StartMenuShortcutDir \"{startMenuDir}\" -SkipRegistry -SkipRuntimeCheck -SkipRunningProcessCheck");
                assert(res1.ExitCode == 0, $"Instalação inicial falhou ({res1.ExitCode}): {res1.StdErr}\n{res1.StdOut}");

                var installedExe = Path.Combine(installRoot, "Ouvira.Windows.exe");
                var manifestPath = Path.Combine(installRoot, "install-manifest.json");
                assert(File.Exists(installedExe) && await File.ReadAllTextAsync(installedExe) == "BIN-0.9.9", "Executável inicial ausente ou incorreto.");
                assert(File.Exists(Path.Combine(installRoot, "stale-old.txt")), "Arquivo legado deveria existir na 0.9.9.");
                assert(File.Exists(Path.Combine(installRoot, "uninstall-ouvira.ps1")), "Desinstalador deve ser copiado para InstallRoot.");
                assert(File.Exists(Path.Combine(desktopDir, "Ouvira.lnk")), "Atalho na Área de Trabalho isolada não foi criado.");
                assert(File.Exists(Path.Combine(startMenuDir, "Ouvira.lnk")), "Atalho no Menu Iniciar isolado não foi criado.");
                assert(File.Exists(Path.Combine(startMenuDir, "Desinstalar Ouvira.lnk")), "Atalho de desinstalação isolado não foi criado.");
                assert(File.Exists(manifestPath), "Manifesto install-manifest.json não foi criado.");

                // 2) Payload com SHA-256 corrompido deve falhar sem alterar instalação existente nem dados.
                WriteFakePayload(payloadCorrupt, "1.0.0", "framework-dependent", "BIN-CORRUPT", corruptChecksum: true);
                var resBad = await RunPowerShellAsync(installScript,
                    $"-PayloadDir \"{payloadCorrupt}\" -InstallRoot \"{installRoot}\" -DataRoot \"{dataRoot}\" -DesktopShortcutDir \"{desktopDir}\" -StartMenuShortcutDir \"{startMenuDir}\" -SkipRegistry -SkipRuntimeCheck -SkipRunningProcessCheck");
                assert(resBad.ExitCode != 0, "Instalação com checksum corrompido deveria falhar.");
                assert(await File.ReadAllTextAsync(installedExe) == "BIN-0.9.9", "Instalação anterior deve permanecer intacta após falha de checksum.");

                // 3) Guardas de segurança: HKLM recusado e InstallRoot == DataRoot recusado.
                var resHklm = await RunPowerShellAsync(installScript,
                    $"-PayloadDir \"{payloadV09}\" -InstallRoot \"{installRoot}\" -DataRoot \"{dataRoot}\" -UninstallRegistryKey \"HKLM:\\Software\\OuviraTest\" -SkipShortcuts -SkipRuntimeCheck -SkipRunningProcessCheck");
                assert(resHklm.ExitCode != 0, "Instalador por usuário deve recusar chave HKLM.");

                var resOverlap = await RunPowerShellAsync(installScript,
                    $"-PayloadDir \"{payloadV09}\" -InstallRoot \"{dataRoot}\" -DataRoot \"{dataRoot}\" -SkipShortcuts -SkipRegistry -SkipRuntimeCheck -SkipRunningProcessCheck");
                assert(resOverlap.ExitCode != 0, "Instalador deve recusar InstallRoot igual a DataRoot.");

                // 4) Upgrade seguro para 1.0.0 remove arquivo legado, grava previousVersion e preserva dados.
                var noteBefore = Path.Combine(installRoot, "antes.txt");
                await File.WriteAllTextAsync(noteBefore, "extra");
                WriteFakePayload(payloadV10, "1.0.0", "framework-dependent", "BIN-1.0.0", includeStaleFile: false);
                var res2 = await RunPowerShellAsync(installScript,
                    $"-PayloadDir \"{payloadV10}\" -InstallRoot \"{installRoot}\" -DataRoot \"{dataRoot}\" -DesktopShortcutDir \"{desktopDir}\" -StartMenuShortcutDir \"{startMenuDir}\" -SkipRegistry -SkipRuntimeCheck -SkipRunningProcessCheck");
                assert(res2.ExitCode == 0, $"Upgrade para 1.0.0 falhou ({res2.ExitCode}): {res2.StdErr}\n{res2.StdOut}");
                assert(await File.ReadAllTextAsync(installedExe) == "BIN-1.0.0", "Executável não foi atualizado para 1.0.0.");
                assert(await File.ReadAllTextAsync(noteBefore) == "extra", "Perdeu a nota durante a atualização.");
                assert(!File.Exists(Path.Combine(installRoot, "stale-old.txt")), "Arquivo legado deveria ser removido no upgrade seguro.");

                using (var doc = JsonDocument.Parse(await File.ReadAllTextAsync(manifestPath)))
                {
                    var root = doc.RootElement;
                    assert(root.GetProperty("version").GetString() == "1.0.0", "Manifesto deveria registrar versão 1.0.0.");
                    assert(root.GetProperty("previousVersion").GetString() == "0.9.9", "Manifesto deveria registrar previousVersion 0.9.9.");
                    assert(root.GetProperty("perUser").GetBoolean(), "Manifesto deve indicar perUser=true.");
                }
                assert(await File.ReadAllTextAsync(stateFile) == "{\"queue\":[\"faixa-a\"]}", "Upgrade não pode alterar windows-state.json.");

                // 5) Desinstalação remove arquivos/atalhos do manifesto, preserva nota extra e TODOS os dados do usuário.
                var extraUserNote = Path.Combine(installRoot, "anotacao-usuario.txt");
                await File.WriteAllTextAsync(extraUserNote, "nao apagar");

                var resUn = await RunPowerShellAsync(uninstallScript,
                    $"-InstallRoot \"{installRoot}\" -DataRoot \"{dataRoot}\" -SkipRegistry -SkipRunningProcessCheck -Quiet");
                assert(resUn.ExitCode == 0, $"Desinstalação falhou ({resUn.ExitCode}): {resUn.StdErr}\n{resUn.StdOut}");

                assert(!File.Exists(installedExe), "Executável deveria ser removido na desinstalação.");
                assert(!File.Exists(manifestPath), "Manifesto deveria ser removido na desinstalação.");
                assert(!File.Exists(Path.Combine(desktopDir, "Ouvira.lnk")), "Atalho da Área de Trabalho deveria ser removido.");
                assert(!File.Exists(Path.Combine(startMenuDir, "Ouvira.lnk")), "Atalho do Menu Iniciar deveria ser removido.");
                assert(!File.Exists(Path.Combine(startMenuDir, "Desinstalar Ouvira.lnk")), "Atalho de desinstalação deveria ser removido.");
                assert(!Directory.Exists(startMenuDir), "Pasta vazia Ouvira do Menu Iniciar deveria ser removida.");
                assert(await File.ReadAllTextAsync(noteBefore) == "extra", "A nota prévia não pertence ao instalador.");
                assert(File.Exists(extraUserNote), "Arquivo extra fora do manifesto deveria ser preservado.");

                assert(await File.ReadAllTextAsync(stateFile) == "{\"queue\":[\"faixa-a\"]}", "Desinstalação deve preservar windows-state.json.");
                assert(await File.ReadAllTextAsync(replayFile) == "{\"entries\":3}", "Desinstalação deve preservar replay-stats.json.");
                assert(File.Exists(offlineFile) && (await File.ReadAllBytesAsync(offlineFile)).SequenceEqual(new byte[] { 1, 2, 3, 4, 5 }),
                    "Desinstalação deve preservar cópias offline.");
            }
            finally
            {
                if (Directory.Exists(tempRoot))
                {
                    try { Directory.Delete(tempRoot, recursive: true); } catch { /* limpeza best-effort */ }
                }
            }
        });
    }

    private static string FindScriptsDirectory()
    {
        var dir = new DirectoryInfo(AppContext.BaseDirectory);
        while (dir is not null)
        {
            var candidate = Path.Combine(dir.FullName, "scripts");
            if (File.Exists(Path.Combine(candidate, "install-ouvira.ps1"))) return candidate;
            var nested = Path.Combine(dir.FullName, "clients", "windows", "scripts");
            if (File.Exists(Path.Combine(nested, "install-ouvira.ps1"))) return nested;
            dir = dir.Parent;
        }
        throw new DirectoryNotFoundException("Diretório clients/windows/scripts não encontrado a partir de BaseDirectory.");
    }

    private static void WriteFakePayload(string dir, string version, string runtimeMode, string exeContent, bool includeStaleFile = false, bool corruptChecksum = false)
    {
        Directory.CreateDirectory(dir);
        var exePath = Path.Combine(dir, "Ouvira.Windows.exe");
        File.WriteAllText(exePath, exeContent, Encoding.UTF8);

        var infoPath = Path.Combine(dir, "package-info.json");
        var infoJson = JsonSerializer.Serialize(new
        {
            product = "Ouvira",
            version,
            architecture = "win-x64",
            runtimeMode,
        });
        File.WriteAllText(infoPath, infoJson, new UTF8Encoding(false));

        var lines = new List<string>();
        var exeHash = corruptChecksum ? new string('0', 64) : Sha256Hex(exePath);
        lines.Add($"{exeHash}  Ouvira.Windows.exe");
        lines.Add($"{Sha256Hex(infoPath)}  package-info.json");

        if (includeStaleFile)
        {
            var stalePath = Path.Combine(dir, "stale-old.txt");
            File.WriteAllText(stalePath, "legacy", Encoding.UTF8);
            lines.Add($"{Sha256Hex(stalePath)}  stale-old.txt");
        }

        File.WriteAllText(Path.Combine(dir, "checksums.sha256"), string.Join("\r\n", lines) + "\r\n", new UTF8Encoding(false));
    }

    private static string Sha256Hex(string path)
    {
        var bytes = File.ReadAllBytes(path);
        return Convert.ToHexString(SHA256.HashData(bytes));
    }

    private static async Task<(int ExitCode, string StdOut, string StdErr)> RunPowerShellAsync(string scriptPath, string args)
    {
        var psi = new ProcessStartInfo
        {
            FileName = "powershell.exe",
            Arguments = $"-NoProfile -NonInteractive -ExecutionPolicy Bypass -File \"{scriptPath}\" {args}",
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            UseShellExecute = false,
            CreateNoWindow = true,
        };
        using var proc = Process.Start(psi) ?? throw new InvalidOperationException("Falha ao iniciar powershell.exe.");
        var stdoutTask = proc.StandardOutput.ReadToEndAsync();
        var stderrTask = proc.StandardError.ReadToEndAsync();
        await proc.WaitForExitAsync().WaitAsync(TimeSpan.FromSeconds(30));
        return (proc.ExitCode, await stdoutTask, await stderrTask);
    }
}
