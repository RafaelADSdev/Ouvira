using Ouvira.Windows.Core;
using System.Text.Json;

using var config = JsonDocument.Parse(File.ReadAllBytes(args[0]));
using var login = JsonDocument.Parse(File.ReadAllBytes(args[1]));
string Setting(string key) => config.RootElement.GetProperty(key).GetString()!;
if (!SupabaseSyncConfig.TryCreate(Setting("supabaseUrl"), Setting("supabaseAnonKey"), out var cfg, out _))
    return 1;
using var http = SupabaseSyncClient.CreateHttpClient();
var sync = new SyncStateCoordinator(new SupabaseSyncClient(cfg, http));
var phase = "settings";
try {
    await sync.CheckAuthSettingsAsync();
    phase = "sign in";
    await sync.SignInWithPasswordAsync(login.RootElement.GetProperty("email").GetString()!,
        login.RootElement.GetProperty("password").GetString()!);
    phase = "find test profile";
    var p = (await sync.LoadProfilesAsync()).Single();
    if (p.Name != "Interop") return 2;
    phase = "link";
    await sync.RegisterNewDeviceLinkAsync(p.Name, p.Id, "Windows");
    phase = "refresh";
    await sync.RefreshSessionAsync();
    phase = "pull";
    var doc = (await sync.PullAllAsync()).Single().Body!;
    if (doc.Current != 2 || doc.PositionMs != 7000 || doc.Repeat != 1 ||
        string.Join(",", doc.Items.Select(t => t.Title)) != "A,B,A") return 3;
    Console.WriteLine("Windows HTTPS OK. Web queue, order, position and repeat preserved.");
    return 0;
} catch (Exception ex) {
    Console.Error.WriteLine("Windows failure " + phase + " " + ex.GetType().Name);
    return 1;
} finally {
    if (sync.IsSignedIn) await sync.SignOutAsync();
}
