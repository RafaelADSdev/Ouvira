// Compilado por interop.mjs junto com o código de clients/windows. O cliente só aceita HTTPS, e essa regra não muda:
// o endereço fictício é levado ao PostgREST local por este transporte, que também responde pelo Auth simulado.
using System.Net;
using System.Text;
using System.Text.Json;
using Ouvira.Windows.Core;

var web = new JsonSerializerOptions(JsonSerializerDefaults.Web);
Console.OutputEncoding = new UTF8Encoding(false);
Console.InputEncoding = new UTF8Encoding(false);
SyncStateCoordinator sync = null!;
while (Console.ReadLine() is { } line)
{
    using var doc = JsonDocument.Parse(line);
    var x = doc.RootElement;
    string Text(string name) => x.GetProperty(name).GetString()!;
    Guid Id(string name) => x.GetProperty(name).GetGuid();
    SyncQueueDocument Body() => x.GetProperty("body").Deserialize<SyncQueueDocument>(web)!;
    async Task<object> Denied(Func<Task> call)
    {
        try { await call(); return new { status = 200 }; }
        catch (SyncTransportException e) { return new { status = e.StatusCode }; }
    }
    object reply;
    switch (Text("step"))
    {
        case "open":
            if (!SupabaseSyncConfig.TryCreate(Text("origin"), Text("key"), out var config, out var error)) throw new Exception(error);
            sync = new(new SupabaseSyncClient(config, new HttpClient(new Local(Text("base"), Text("bearer"), Text("user")))));
            await sync.SignInWithPasswordAsync("local@example.invalid", "fixture-password");
            reply = new { };
            break;
        case "link":
            var profile = (await sync.LoadProfilesAsync()).Single(p => p.Id == Id("profile"));
            reply = new { name = profile.Name, device = (await sync.RegisterNewDeviceLinkAsync(profile.Name, profile.Id, "Windows")).DeviceId };
            break;
        case "pull":
            reply = new { documents = (await sync.PullAllAsync()).Select(d => new { d.Id, d.Version, d.Body }) };
            break;
        case "push":
            reply = new { status = (await sync.PushQueueAsync(Body(), Id("id"), x.GetProperty("base").GetInt64())).Status };
            break;
        case "control":
            reply = new { status = await sync.ControlAsync(Id("target"), "next") };
            break;
        case "share":
            sync.SelectGroup((await sync.LoadGroupsAsync()).Single(g => g.Id == Id("group")));
            var row = (await sync.LoadSharesAsync()).Single(s => s.Id == Id("id"));
            var share = await sync.GetShareAsync(row.Id);
            int? removeStatus = null;
            try { await sync.RemoveShareAsync(row.Id); } catch (SyncTransportException e) { removeStatus = e.StatusCode; }
            reply = new { share.Name, share.Mine, share.CanRemove, share.Body.Items, removeStatus };
            break;
        case "devices":
            var linked = sync.DeviceId;
            reply = new { self = (await sync.LoadDevicesAsync()).Single(d => d.Id == linked).Revoked };
            break;
        case "shareDenied": var wanted = Id("id"); reply = await Denied(() => sync.GetShareAsync(wanted)); break;
        case "pullDenied": reply = await Denied(() => sync.PullAllAsync()); break;
        case "pushDenied": var body = Body(); reply = await Denied(() => sync.PushQueueAsync(body)); break;
        case "controlDenied": var target = Id("target"); reply = await Denied(() => sync.ControlAsync(target, "next")); break;
        default: throw new Exception("Passo desconhecido");
    }
    Console.WriteLine(JsonSerializer.Serialize(reply, web));
}

sealed class Local(string rest, string bearer, string user) : DelegatingHandler(new HttpClientHandler { AllowAutoRedirect = false, UseProxy = false })
{
    protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken ct)
    {
        var path = request.RequestUri!.AbsolutePath;
        if (path == "/auth/v1/token")
            return Task.FromResult(new HttpResponseMessage(HttpStatusCode.OK) { Content = new StringContent(JsonSerializer.Serialize(new {
                access_token = bearer, refresh_token = "fixture-refresh", token_type = "bearer", expires_in = 600, user = new { id = user } }), Encoding.UTF8, "application/json") });
        if (!path.StartsWith("/rest/v1/")) throw new InvalidOperationException("Rota inesperada");
        request.RequestUri = new Uri(rest + path["/rest/v1".Length..]);
        return base.SendAsync(request, ct);
    }
}
