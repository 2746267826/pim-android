using System.Net;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using Hangfire;
using Hangfire.Common;
using Hangfire.States;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Mvc.Testing;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using Pim.Core.Notes;
using Pim.Infrastructure.Notes;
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
                .UseSetting("NativeNotes:StorageRoot", Path.Combine(root, "materials")).UseSetting("ManagedStorage:Root", Path.Combine(root, "binary"))
                .ConfigureServices(services => services.AddSingleton<IBackgroundJobClient, NoopBackgroundJobs>()));
        var users = new Dictionary<string, Guid>(StringComparer.Ordinal)
        {
            ["notes-qa-root"] = await AuthRegistrationTestHost.SeedUserAsync(factory, "notes-qa-root", "admin"),
            ["notes-qa-alice"] = await AuthRegistrationTestHost.SeedUserAsync(factory, "notes-qa-alice", "user"),
            ["notes-qa-bob"] = await AuthRegistrationTestHost.SeedUserAsync(factory, "notes-qa-bob", "user"),
        };
        using var upstream = factory.CreateClient(new WebApplicationFactoryClientOptions { AllowAutoRedirect = false });
        var builder = WebApplication.CreateBuilder(); builder.Logging.ClearProviders(); builder.WebHost.UseUrls("http://127.0.0.1:0");
        await using var app = builder.Build();
        var gate = new object();
        string? nextFault = null; var faultCount = 0; string? faultVersionId = null;
        var receivedParts = 0; var completedCalls = 0; var faultedCalls = 0;
        string? holdVersionId = null; TaskCompletionSource<bool>? holdGate = null;
        var heldCalls = 0; var releasedCalls = 0;
        var processingHeld = 0; var processingReleased = 0;
        TaskCompletionSource<bool>? processingHoldGate = null;
        var searches = new List<object>();
        var seeds = new List<object>();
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
                    processingHeld, processingReleased,
                    processingHoldActive = processingHoldGate is not null,
                    holdVersionId, nextFault, faultCount, faultVersionId,
                    searches, seeds,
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
        static long LongQuery(HttpRequest request, string name, long fallback)
            => long.TryParse(request.Query[name].ToString(), out var value) ? value : fallback;
        static JsonElement? JsonOrNull(JsonElement parent, string name)
            => parent.TryGetProperty(name, out var value) && value.ValueKind != JsonValueKind.Null
                ? value
                : null;
        static string? TextOrNull(JsonElement parent, string name)
            => JsonOrNull(parent, name) is { } value && value.ValueKind == JsonValueKind.String
                ? value.GetString()
                : null;
        static async Task WriteNoteAsync(
            WebApplicationFactory<Program> factory,
            Guid owner,
            Guid noteId,
            Guid versionId,
            long revision,
            long createdAtMillis,
            long? updatedAtMillis,
            string title,
            string body)
        {
            var block = new { id = Guid.NewGuid().ToString("D"), kind = "markdown", text = body };
            var note = new Dictionary<string, object?>
            {
                ["schemaVersion"] = 1,
                ["id"] = noteId.ToString("D"),
                ["title"] = title,
                ["revision"] = revision,
                ["createdAtMillis"] = createdAtMillis,
                ["blocks"] = new[] { block },
            };
            if (updatedAtMillis is { } updatedAt) note["updatedAtMillis"] = updatedAt;
            var noteJson = JsonSerializer.Serialize(note);
            var markdown = body;
            var inputJson = JsonSerializer.Serialize(new
            {
                schemaVersion = 1,
                id = versionId.ToString("D"),
                createdAtMillis,
                note = JsonSerializer.Deserialize<JsonElement>(noteJson),
                recordings = Array.Empty<object>(),
            });
            var noteBytes = Encoding.UTF8.GetBytes(noteJson);
            var markdownBytes = Encoding.UTF8.GetBytes(markdown);
            var files = new object[]
            {
                new { path = "note.json", kind = "Document", sha256 = Hash(noteBytes), sizeBytes = noteBytes.Length },
                new { path = "document.md", kind = "Markdown", sha256 = Hash(markdownBytes), sizeBytes = markdownBytes.Length },
            };
            var manifestJson = JsonSerializer.Serialize(new
            {
                schemaVersion = 1,
                versionId = versionId.ToString("D"),
                noteId = noteId.ToString("D"),
                revision,
                inputSha256 = Hash(Encoding.UTF8.GetBytes(inputJson)),
                files,
            });
            var store = factory.Services.GetRequiredService<NoteMaterialUploadStore>();
            await store.BeginAsync(owner, new BeginNoteMaterialUploadRequest(
                versionId, noteId, null, inputJson, manifestJson, true));
            await store.UploadPartAsync(owner, versionId, 0, 0, Hash(noteBytes),
                new MemoryStream(noteBytes), default);
            await store.UploadPartAsync(owner, versionId, 1, 0, Hash(markdownBytes),
                new MemoryStream(markdownBytes), default);
            await store.CompleteAsync(owner, versionId);
        }
        static string Hash(byte[] value) =>
            Convert.ToHexString(SHA256.HashData(value)).ToLowerInvariant();
        app.Run(async context =>
        {
            var path = context.Request.Path.Value ?? "";
            if (path == "/__qa/search-seed")
            {
                var ownerName = context.Request.Query["owner"].ToString();
                var token = context.Request.Query["token"].ToString();
                if (!users.TryGetValue(ownerName, out var owner) || string.IsNullOrWhiteSpace(token))
                {
                    context.Response.StatusCode = 400;
                    await context.Response.WriteAsJsonAsync(new { error = "owner and token are required" });
                    return;
                }
                var kind = context.Request.Query["kind"].ToString() is { Length: > 0 } selected ? selected : "body";
                var suffix = context.Request.Query["suffix"].ToString() is { Length: > 0 } marker ? marker : "one";
                var noteId = Guid.TryParse(context.Request.Query["noteId"].ToString(), out var requestedNoteId)
                    ? requestedNoteId
                    : Guid.NewGuid();
                var seededVersionId = Guid.TryParse(context.Request.Query["versionId"].ToString(), out var requestedVersionId)
                    ? requestedVersionId
                    : Guid.NewGuid();
                var revision = LongQuery(context.Request, "revision", 1);
                var createdAt = LongQuery(context.Request, "createdAtMillis",
                    DateTimeOffset.UtcNow.AddDays(-10).ToUnixTimeMilliseconds());
                var hasUpdatedAt = long.TryParse(context.Request.Query["updatedAtMillis"].ToString(), out var updatedAt);
                var title = kind == "title"
                    ? $"{token} 标题命中 {suffix}"
                    : $"正文命中 {suffix}";
                var body = kind == "title"
                    ? $"正文不包含目标词，仅标题可命中。{suffix}"
                    : $"正文包含 {token}，用于真实搜索取证。{suffix}";
                try
                {
                    await WriteNoteAsync(factory, owner, noteId, seededVersionId, revision, createdAt,
                        hasUpdatedAt ? updatedAt : null, title, body);
                }
                catch (Exception error)
                {
                    WriteEvent($"search-seed-error owner={ownerName} note={noteId} error={error.GetType().Name}");
                    context.Response.StatusCode = 500;
                    await context.Response.WriteAsJsonAsync(new { error = error.Message });
                    return;
                }
                var seeded = new
                {
                    owner = ownerName,
                    noteId = noteId.ToString("D"),
                    versionId = seededVersionId.ToString("D"),
                    title,
                    body,
                    kind,
                    revision,
                    createdAtMillis = createdAt,
                    updatedAtMillis = hasUpdatedAt ? updatedAt : (long?)null,
                };
                lock (gate) seeds.Add(seeded);
                WriteEvent($"search-seed owner={ownerName} note={noteId} kind={kind} created={createdAt} updated={(hasUpdatedAt ? updatedAt.ToString() : "null")}");
                await context.Response.WriteAsJsonAsync(seeded);
                return;
            }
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
                TaskCompletionSource<bool>? pendingProcessing = null;
                lock (gate)
                {
                    nextFault = null; faultCount = 0; faultVersionId = null;
                    pending = holdGate; holdVersionId = null; holdGate = null;
                    pendingProcessing = processingHoldGate; processingHoldGate = null;
                    WriteEvent("reset");
                }
                // Never leave a request parked for the full timeout when the owning case ends.
                pending?.TrySetResult(true);
                pendingProcessing?.TrySetResult(true);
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
            if (path == "/__qa/processing-release")
            {
                TaskCompletionSource<bool>? pending = null;
                lock (gate)
                {
                    pending = processingHoldGate;
                    processingHoldGate = null;
                    if (pending != null) processingReleased++;
                    WriteEvent($"processing-release matched={pending != null} processingReleased={processingReleased}");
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
            if (path == "/__qa/processing-run")
            {
                static Guid RequiredGuid(HttpRequest request, string name)
                    => Guid.TryParse(request.Query[name].ToString(), out var value) && value != Guid.Empty
                        ? value
                        : throw new InvalidOperationException($"Missing or invalid {name}");
                var owner = RequiredGuid(context.Request, "owner");
                var asrTaskId = RequiredGuid(context.Request, "asrTaskId");
                var derivedTaskId = RequiredGuid(context.Request, "derivedTaskId");
                var stage = context.Request.Query["stage"].ToString() is { Length: > 0 } selectedStage
                    ? selectedStage
                    : "both";
                var holdAfterAsr = context.Request.Query["holdAfterAsr"].ToString() == "true";
                if (stage is not ("both" or "asr" or "derived"))
                    throw new InvalidOperationException($"Unsupported processing stage {stage}");
                var trace = new List<string>();
                var asrPhase = "unknown"; var derivedPhase = "not-run";
                DateTimeOffset? asrUpdatedAt = null; DateTimeOffset? derivedUpdatedAt = null;
                try
                {
                    // Hangfire is disabled on this isolated host. Invoke the same durable job bodies
                    // that the recurring dispatchers enqueue, with the real stores and model clients.
                    using var scope = factory.Services.CreateScope();
                    var services = scope.ServiceProvider;
                    var asrStore = services.GetRequiredService<NoteAsrTaskStore>();
                    var derivedStore = services.GetRequiredService<NoteDerivedStore>();
                    var asrJob = services.GetRequiredService<NoteAsrJob>();
                    var derivedJob = services.GetRequiredService<NoteDerivedJob>();
                    if (stage is "both" or "asr")
                    {
                        for (var attempt = 0; attempt < 8; attempt++)
                        {
                            var described = NoteAsrTaskStore.Describe(
                                await asrStore.ReadAsync(owner, asrTaskId, context.RequestAborted));
                            asrPhase = described.Phase; asrUpdatedAt = described.UpdatedAt;
                            trace.Add($"asr-{attempt}:{asrPhase}");
                            if (asrPhase is "Succeeded" or "NeedsAttention" or "Stopped") break;
                            await asrJob.RunAsync(owner, asrTaskId, context.RequestAborted);
                        }
                        var finalAsr = NoteAsrTaskStore.Describe(
                            await asrStore.ReadAsync(owner, asrTaskId, context.RequestAborted));
                        asrPhase = finalAsr.Phase; asrUpdatedAt = finalAsr.UpdatedAt;
                        trace.Add($"asr-final:{asrPhase}");
                    }
                    if (stage == "derived")
                    {
                        var described = NoteAsrTaskStore.Describe(
                            await asrStore.ReadAsync(owner, asrTaskId, context.RequestAborted));
                        asrPhase = described.Phase; asrUpdatedAt = described.UpdatedAt;
                        trace.Add($"asr-read:{asrPhase}");
                    }
                    if (holdAfterAsr)
                    {
                        TaskCompletionSource<bool> held;
                        lock (gate)
                        {
                            processingHeld++;
                            held = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
                            processingHoldGate = held;
                            WriteEvent($"processing-held owner={owner} asr={asrTaskId}:{asrPhase} derived={derivedTaskId} held={processingHeld}");
                        }
                        await Task.WhenAny(held.Task, Task.Delay(TimeSpan.FromMinutes(10), context.RequestAborted));
                    }
                    if ((stage is "both" or "derived") && asrPhase == "Succeeded")
                    {
                        for (var attempt = 0; attempt < 12; attempt++)
                        {
                            var state = await derivedStore.ReadTaskAsync(owner, derivedTaskId, context.RequestAborted);
                            derivedPhase = NoteDerivedStore.DescribePhase(state);
                            derivedUpdatedAt = state.UpdatedAt;
                            trace.Add($"derived-{attempt}:{derivedPhase}");
                            if (derivedPhase is "Succeeded" or "NeedsAttention" or "Blocked" or "Stopped") break;
                            await derivedJob.RunAsync(owner, derivedTaskId, context.RequestAborted);
                        }
                        var finalDerived = await derivedStore.ReadTaskAsync(owner, derivedTaskId, context.RequestAborted);
                        derivedPhase = NoteDerivedStore.DescribePhase(finalDerived);
                        derivedUpdatedAt = finalDerived.UpdatedAt;
                        trace.Add($"derived-final:{derivedPhase}");
                    }
                    else if ((stage is "both" or "derived") && asrPhase != "Succeeded")
                    {
                        var waiting = await derivedStore.ReadTaskAsync(owner, derivedTaskId, context.RequestAborted);
                        derivedPhase = NoteDerivedStore.DescribePhase(waiting);
                        derivedUpdatedAt = waiting.UpdatedAt;
                        trace.Add($"derived-skipped-asr:{asrPhase}");
                    }
                }
                catch (Exception error)
                {
                    WriteEvent($"processing-run-error owner={owner} asr={asrTaskId} derived={derivedTaskId} {error.GetType().Name}: {error.Message}");
                    context.Response.StatusCode = 500;
                    await context.Response.WriteAsJsonAsync(new
                    {
                        owner, asrTaskId, derivedTaskId, asrPhase, derivedPhase, asrUpdatedAt, derivedUpdatedAt, trace,
                        error = $"{error.GetType().Name}: {error.Message}",
                    });
                    return;
                }
                WriteEvent($"processing-run owner={owner} asr={asrTaskId}:{asrPhase} derived={derivedTaskId}:{derivedPhase} trace={string.Join('|', trace)}");
                await context.Response.WriteAsJsonAsync(new
                {
                    owner, asrTaskId, derivedTaskId, asrPhase, derivedPhase, asrUpdatedAt, derivedUpdatedAt, trace,
                });
                return;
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
            if (path == "/api/v1/search" && context.Request.Method == "GET")
            {
                var bytes = await response.Content.ReadAsByteArrayAsync(context.RequestAborted);
                object? revision = null;
                var totalCount = (int?)null;
                var errorCode = (int?)null;
                string? errorMessage = null;
                var items = Array.Empty<object>();
                if (response.Content.Headers.ContentType?.MediaType == "application/json")
                {
                    try
                    {
                        using var document = JsonDocument.Parse(bytes);
                        if (JsonOrNull(document.RootElement, "code") is { } code &&
                            code.TryGetInt32(out var parsedCode))
                            errorCode = parsedCode;
                        errorMessage = TextOrNull(document.RootElement, "message");
                        if (document.RootElement.TryGetProperty("data", out var data) &&
                            data.ValueKind == JsonValueKind.Object)
                        {
                            revision = TextOrNull(data, "resultSetRevision");
                            if (JsonOrNull(data, "totalCount") is { } total &&
                                total.ValueKind == JsonValueKind.Number && total.TryGetInt32(out var count))
                                totalCount = count;
                            if (JsonOrNull(data, "items") is { } itemArray &&
                                itemArray.ValueKind == JsonValueKind.Array)
                            {
                                items = itemArray.EnumerateArray().Select(item => (object)new
                                {
                                    id = TextOrNull(item, "id"),
                                    updatedAt = TextOrNull(item, "updatedAt"),
                                    matchedFields = JsonOrNull(item, "matchedFields") is { } matched &&
                                                    matched.ValueKind == JsonValueKind.Array
                                        ? matched.EnumerateArray().Select(value => value.GetString()).ToArray()
                                        : Array.Empty<string>(),
                                    locations = JsonOrNull(item, "fieldLocations") is { } locations &&
                                                locations.ValueKind == JsonValueKind.Array
                                        ? (object[])locations.EnumerateArray().Select(location => new
                                        {
                                            field = TextOrNull(location, "field"),
                                            label = TextOrNull(location, "label"),
                                            index = JsonOrNull(location, "index") is { } index &&
                                                    index.TryGetInt32(out var parsedIndex)
                                                ? parsedIndex
                                                : (int?)null,
                                        }).ToArray()
                                        : Array.Empty<object>(),
                                }).ToArray();
                            }
                        }
                    }
                    catch (JsonException error)
                    {
                        WriteEvent($"search-response-parse-error {error.GetType().Name}");
                    }
                }
                var correlation = response.Headers.TryGetValues("X-Correlation-Id", out var values)
                    ? values.FirstOrDefault()
                    : null;
                var call = new
                {
                    q = context.Request.Query["q"].ToString(),
                    scope = context.Request.Query["scope"].ToString(),
                    match = context.Request.Query["match"].ToString(),
                    sort = context.Request.Query["sort"].ToString(),
                    page = context.Request.Query["page"].ToString(),
                    pageSize = context.Request.Query["pageSize"].ToString(),
                    noteFields = context.Request.Query["noteFields"].ToString(),
                    requestedRevision = context.Request.Query["resultSetRevision"].ToString() is { Length: > 0 } requested
                        ? requested
                        : null,
                    status = (int)response.StatusCode,
                    authenticated = context.Request.Headers.Authorization.ToString()
                        .StartsWith("Bearer ", StringComparison.Ordinal),
                    correlationId = correlation,
                    errorCode,
                    errorMessage,
                    resultSetRevision = revision,
                    totalCount,
                    items,
                };
                lock (gate) searches.Add(call);
                WriteEvent($"search q='{context.Request.Query["q"]}' page={context.Request.Query["page"]} sort={context.Request.Query["sort"]} status={(int)response.StatusCode} revision={revision ?? "null"}");
                context.Response.StatusCode = (int)response.StatusCode;
                foreach (var header in response.Headers.Concat(response.Content.Headers))
                    if (header.Key is not ("Transfer-Encoding" or "Content-Length"))
                        context.Response.Headers[header.Key] = header.Value.ToArray();
                await context.Response.Body.WriteAsync(bytes, context.RequestAborted);
                return;
            }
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

    private sealed class NoopBackgroundJobs : IBackgroundJobClient
    {
        public string Create(Job job, IState state) => Guid.NewGuid().ToString("N");
        public bool ChangeState(string jobId, IState state, string expectedState) => true;
    }
}
