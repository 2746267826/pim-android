using System.Net;
using System.Text.Json;
using System.Text.RegularExpressions;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Mvc.Testing;
using Microsoft.Extensions.Logging;
using Pim.UnitTests.Api;
using Xunit;

namespace Pim.UnitTests.Notes;

// Local device-QA source only. Copy into the sibling API test project temporarily; never compile into the Android product.
public sealed class TemporaryAndroidUploadHostTests
{
    [Fact]
    public async Task ServeActualTestApiOnLoopbackForAndroid()
    {
        var root = Environment.GetEnvironmentVariable("PIM_ANDROID_UPLOAD_QA_ROOT") ?? throw new InvalidOperationException("Missing isolated QA root");
        Directory.CreateDirectory(root);
        await using var factory = AuthRegistrationTestHost.Create(AuthRegistrationTestHost.NewDbName("android-note-upload"))
            .WithWebHostBuilder(b => b.UseEnvironment("Test").UseSetting("DataProtection:KeysPath", Path.Combine(root, "keys"))
                .UseSetting("Jwt:PrivateKeyPath", Path.Combine(root, "missing-isolated-jwt.pem"))
                .UseSetting("NativeNotes:StorageRoot", Path.Combine(root, "materials")).UseSetting("ManagedStorage:Root", Path.Combine(root, "binary")));
        await AuthRegistrationTestHost.SeedUserAsync(factory, "notes-qa-root", "admin");
        await AuthRegistrationTestHost.SeedUserAsync(factory, "notes-qa-alice", "user");
        await AuthRegistrationTestHost.SeedUserAsync(factory, "notes-qa-bob", "user");
        using var upstream = factory.CreateClient(new WebApplicationFactoryClientOptions { AllowAutoRedirect = false });
        var builder = WebApplication.CreateBuilder(); builder.Logging.ClearProviders(); builder.WebHost.UseUrls("http://127.0.0.1:0");
        await using var app = builder.Build();
        var gate = new object();
        string? nextFault = null; var faultCount = 0; string? faultVersionId = null;
        var receivedParts = 0; var completedCalls = 0; var faultedCalls = 0;
        string? holdVersionId = null; TaskCompletionSource<bool>? holdGate = null;
        var heldCalls = 0; var releasedCalls = 0;
        var eventsFile = Path.Combine(root, "events.jsonl");
        void WriteEvent(string line)
        {
            lock (gate) File.AppendAllText(eventsFile, $"{DateTimeOffset.UtcNow:O} host {line}\n");
        }
        object Summary()
        {
            lock (gate)
            {
                return new
                {
                    receivedParts, completedCalls, heldCalls, releasedCalls, faultedCalls,
                    holdVersionId, nextFault, faultCount, faultVersionId,
                    events = File.Exists(eventsFile) ? File.ReadAllLines(eventsFile) : Array.Empty<string>(),
                };
            }
        }
        static string? VersionIdInPath(string path)
        {
            var parts = path.Split('/');
            for (var i = 0; i + 1 < parts.Length; i++) if (parts[i] == "versions") return parts[i + 1];
            return null;
        }
        app.Run(async context =>
        {
            var path = context.Request.Path.Value ?? "";
            if (path == "/__qa/fault")
            {
                lock (gate)
                {
                    nextFault = context.Request.Query["kind"].ToString();
                    // Scope the fault to one material version when supplied, so a failed case cannot
                    // poison a later case that runs on the same isolated host.
                    faultVersionId = context.Request.Query["versionId"].ToString() is { Length: > 0 } scope ? scope : null;
                    // count omitted => one shot; count=0 => keep failing until the kind is cleared (kind=none).
                    faultCount = int.TryParse(context.Request.Query["count"], out var n) && n >= 0 ? n : 1;
                    if (faultCount == 0 && nextFault is "part" or "complete" or "part-unavailable") faultCount = -1;
                    WriteEvent($"fault kind={nextFault} count={faultCount} version={faultVersionId ?? "*"}");
                }
                await context.Response.WriteAsync("armed"); return;
            }
            if (path == "/__qa/reset")
            {
                TaskCompletionSource<bool>? pending = null;
                lock (gate)
                {
                    nextFault = null; faultCount = 0; faultVersionId = null;
                    pending = holdGate; holdVersionId = null; holdGate = null;
                    WriteEvent("reset");
                }
                // Never leave a request parked for the full timeout when the owning case ends.
                pending?.TrySetResult(true);
                await context.Response.WriteAsync("reset"); return;
            }
            if (path == "/__qa/hold")
            {
                var version = context.Request.Query["versionId"].ToString();
                lock (gate)
                {
                    holdVersionId = version;
                    holdGate = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
                    WriteEvent($"hold-armed version={version}");
                }
                await context.Response.WriteAsync("armed"); return;
            }
            if (path == "/__qa/release")
            {
                var version = context.Request.Query["versionId"].ToString();
                TaskCompletionSource<bool>? pending = null;
                lock (gate)
                {
                    if (holdVersionId == version)
                    {
                        pending = holdGate; holdVersionId = null; holdGate = null; releasedCalls++;
                    }
                    WriteEvent($"release version={version} matched={pending != null} releasedCalls={releasedCalls}");
                }
                pending?.TrySetResult(true);
                await context.Response.WriteAsync("released"); return;
            }
            if (path == "/__qa/event")
            {
                var body = "";
                using (var reader = new StreamReader(context.Request.Body)) body = await reader.ReadToEndAsync();
                WriteEvent("test " + Regex.Replace(body, "[\\r\\n]+", " "));
                await context.Response.WriteAsync("ok"); return;
            }
            if (path == "/__qa/summary")
            {
                await context.Response.WriteAsJsonAsync(Summary());
                return;
            }
            var part = path.Contains("/parts/", StringComparison.Ordinal) && context.Request.Method == "PUT";
            var complete = path.EndsWith("/complete", StringComparison.Ordinal);
            var versionId = VersionIdInPath(path);
            var blockPart = false;
            lock (gate)
            {
                if (part && nextFault == "part-unavailable" && faultVersionId == versionId && faultCount != 0)
                {
                    if (faultCount > 0) faultCount--;
                    blockPart = true;
                    faultedCalls++;
                    WriteEvent($"blocked-503 part version={versionId} faultedCalls={faultedCalls}");
                }
            }
            if (blockPart)
            {
                context.Response.StatusCode = 503;
                await context.Response.WriteAsJsonAsync(new { code = 50301, message = "Synthetic service outage before storage" });
                return;
            }
            using var request = new HttpRequestMessage(new HttpMethod(context.Request.Method), "http://localhost" + context.Request.Path + context.Request.QueryString);
            if (context.Request.ContentLength is > 0 || context.Request.Headers.ContainsKey("Transfer-Encoding")) request.Content = new StreamContent(context.Request.Body);
            foreach (var header in context.Request.Headers)
                if (header.Key is not ("Host" or "Transfer-Encoding"))
                    if (!request.Headers.TryAddWithoutValidation(header.Key, header.Value.ToArray())) request.Content?.Headers.TryAddWithoutValidation(header.Key, header.Value.ToArray());
            using var response = await upstream.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, context.RequestAborted);
            if (response.IsSuccessStatusCode)
            {
                if (part) Interlocked.Increment(ref receivedParts);
                if (complete) Interlocked.Increment(ref completedCalls);
                TaskCompletionSource<bool>? wait = null;
                var fault = false;
                lock (gate)
                {
                    // Hold the real success response for the armed version until the test releases it.
                    if (complete && holdVersionId != null && versionId == holdVersionId)
                    {
                        heldCalls++;
                        wait = holdGate;
                        WriteEvent($"held complete version={versionId} heldCalls={heldCalls}");
                    }
                    if ((part && nextFault == "part" || complete && nextFault == "complete") &&
                        (faultVersionId == null || faultVersionId == versionId) && faultCount != 0)
                    {
                        if (faultCount > 0)
                        {
                            faultCount--;
                            if (faultCount == 0) nextFault = null;
                        }
                        fault = true;
                        faultedCalls++;
                        WriteEvent($"rewrite-503 {(part ? "part" : "complete")} version={versionId} faultedCalls={faultedCalls}");
                    }
                }
                if (fault)
                {
                    context.Response.StatusCode = 503;
                    await context.Response.WriteAsJsonAsync(new { code = 50301, message = "Synthetic lost acknowledgement after actual storage" });
                    return;
                }
                if (wait != null) await Task.WhenAny(wait.Task, Task.Delay(TimeSpan.FromMinutes(10)));
            }
            context.Response.StatusCode = (int)response.StatusCode;
            foreach (var header in response.Headers.Concat(response.Content.Headers))
                if (header.Key is not ("Transfer-Encoding" or "Content-Length")) context.Response.Headers[header.Key] = header.Value.ToArray();
            await response.Content.CopyToAsync(context.Response.Body, context.RequestAborted);
        });
        await app.StartAsync();
        await File.WriteAllTextAsync(Path.Combine(root, "ready.json"), JsonSerializer.Serialize(new { url = app.Urls.Single(), boundary = "Actual Test API, isolated synthetic accounts/materials, loopback only" }));
        var stop = Path.Combine(root, "stop"); var deadline = DateTimeOffset.UtcNow.AddHours(2);
        while (!File.Exists(stop) && DateTimeOffset.UtcNow < deadline) await Task.Delay(500);
        var summary = JsonSerializer.Serialize(Summary());
        await File.WriteAllTextAsync(Path.Combine(root, "summary.json"), summary);
        await app.StopAsync();
    }
}
