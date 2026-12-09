using System.Net;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Mvc.Testing;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using Pim.Core.Notes;
using Pim.Core.Modules;
using Pim.Infrastructure.Notes;
using Pim.Infrastructure.Auth;
using Pim.Infrastructure.Data;
using Pim.Infrastructure.Data.Entities;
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
        var eventFault = new OneShotEventFailure();
        await using var factory = AuthRegistrationTestHost.Create(AuthRegistrationTestHost.NewDbName("android-note-upload"))
            .WithWebHostBuilder(b => b.UseEnvironment("Test").UseSetting("DataProtection:KeysPath", Path.Combine(root, "keys"))
                .UseSetting("Jwt:PrivateKeyPath", Path.Combine(root, "missing-isolated-jwt.pem"))
                .UseSetting("NativeNotes:StorageRoot", Path.Combine(root, "materials")).UseSetting("ManagedStorage:Root", Path.Combine(root, "binary"))
                .ConfigureServices(services => services.AddSingleton<ISearchProvider>(eventFault)));
        var users = new Dictionary<string, Guid>(StringComparer.Ordinal)
        {
            ["notes-qa-root"] = await AuthRegistrationTestHost.SeedUserAsync(factory, "notes-qa-root", "admin"),
            ["notes-qa-alice"] = await SeedPairedUserAsync(factory),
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
        var searches = new List<object>();
        var seeds = new List<object>();
        // These counters describe only reads in this temporary host, without response content or credentials.
        var currentReads = 0;
        var materialReads = 0;
        var heldReads = 0;
        var releasedReads = 0;
        var completedWindows = 0;
        var simulatedFailures = 0;
        string? windowKey = null;
        TaskCompletionSource<bool>? window = null;
        bool failNextPage = false;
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
                    searches = searches.ToArray(), seeds = seeds.ToArray(),
                    currentReads, materialReads, heldReads, releasedReads, completedWindows, simulatedFailures,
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
        static async Task<(string InputSha256, string NoteSha256, string ManifestSha256, string BlockId)> WriteNoteAsync(
            WebApplicationFactory<Program> factory,
            Guid owner,
            Guid noteId,
            Guid versionId,
            Guid? baseVersionId,
            long revision,
            long createdAtMillis,
            long? updatedAtMillis,
            string title,
            string body,
            string? summary,
            string? overview,
            IReadOnlyList<string>? tags)
        {
            var blockId = Guid.NewGuid().ToString("D");
            var block = new { id = blockId, kind = "markdown", text = body };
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
            if (!string.IsNullOrWhiteSpace(summary)) note["summary"] = summary;
            if (!string.IsNullOrWhiteSpace(overview)) note["overview"] = overview;
            if (tags is { Count: > 0 }) note["tags"] = tags;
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
                versionId, noteId, baseVersionId, inputJson, manifestJson, true));
            await store.UploadPartAsync(owner, versionId, 0, 0, Hash(noteBytes),
                new MemoryStream(noteBytes), default);
            await store.UploadPartAsync(owner, versionId, 1, 0, Hash(markdownBytes),
                new MemoryStream(markdownBytes), default);
            await store.CompleteAsync(owner, versionId);
            return (
                Hash(Encoding.UTF8.GetBytes(inputJson)),
                Hash(noteBytes),
                Hash(Encoding.UTF8.GetBytes(manifestJson)),
                blockId);
        }
        static string Hash(byte[] value) =>
            Convert.ToHexString(SHA256.HashData(value)).ToLowerInvariant();
        app.Run(async context =>
        {
            var path = context.Request.Path.Value ?? "";
            if (path == "/__qa/read-window")
            {
                var action = context.Request.Query["action"].ToString();
                var key = context.Request.Query["key"].ToString();
                lock (gate)
                {
                    switch (action)
                    {
                        case "hold" when window == null && (key == "second-page" || key == "current-note"):
                            windowKey = key;
                            window = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
                            break;
                        case "release":
                            if (window?.TrySetResult(true) == true) releasedReads++;
                            windowKey = null;
                            window = null;
                            break;
                        case "fail-event" when !string.IsNullOrWhiteSpace(key):
                            eventFault.Arm(key);
                            break;
                        case "fail-second-page":
                            failNextPage = true;
                            break;
                        default:
                            context.Response.StatusCode = 400;
                            break;
                    }
                }
                await context.Response.WriteAsJsonAsync(new { action, key });
                return;
            }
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
                if (kind == "web-continuation")
                {
                    var package = await SeedWebContinuationAsync(factory, owner, context.RequestAborted);
                    await context.Response.WriteAsJsonAsync(package);
                    return;
                }
                var suffix = context.Request.Query["suffix"].ToString() is { Length: > 0 } marker ? marker : "one";
                var noteId = Guid.TryParse(context.Request.Query["noteId"].ToString(), out var requestedNoteId)
                    ? requestedNoteId
                    : Guid.NewGuid();
                var seededVersionId = Guid.TryParse(context.Request.Query["versionId"].ToString(), out var requestedVersionId)
                    ? requestedVersionId
                    : Guid.NewGuid();
                var baseVersionId = Guid.TryParse(context.Request.Query["baseVersionId"].ToString(), out var requestedBaseVersionId)
                    ? requestedBaseVersionId
                    : (Guid?)null;
                var revision = LongQuery(context.Request, "revision", 1);
                var createdAt = LongQuery(context.Request, "createdAtMillis",
                    DateTimeOffset.UtcNow.AddDays(-10).ToUnixTimeMilliseconds());
                var hasUpdatedAt = long.TryParse(context.Request.Query["updatedAtMillis"].ToString(), out var updatedAt);
                var title = context.Request.Query["title"].ToString() is { Length: > 0 } explicitTitle
                    ? explicitTitle
                    : kind == "title"
                        ? $"{token} 标题命中 {suffix}"
                        : $"来源命中 {kind} {suffix}";
                var body = context.Request.Query["body"].ToString() is { Length: > 0 } explicitBody
                    ? explicitBody
                    : kind == "body"
                        ? $"正文包含 {token}，用于真实搜索取证。{suffix}"
                        : $"正文不包含目标词。{suffix}";
                var summary = context.Request.Query["summary"].ToString() is { Length: > 0 } explicitSummary
                    ? explicitSummary
                    : kind == "summary" ? token : null;
                var overview = context.Request.Query["overview"].ToString() is { Length: > 0 } explicitOverview
                    ? explicitOverview
                    : kind == "overview" ? token : null;
                var explicitTags = context.Request.Query["tags"].ToString();
                IReadOnlyList<string>? tags = explicitTags.Length > 0
                    ? explicitTags.Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries)
                    : kind == "tags" ? new[] { token } : null;
                try
                {
                    var hashes = await WriteNoteAsync(factory, owner, noteId, seededVersionId, baseVersionId,
                        revision, createdAt, hasUpdatedAt ? updatedAt : null, title, body, summary, overview, tags);
                    if (kind == "transcript")
                        await SeedLegacyTranscriptAsync(factory, owner, seededVersionId, 0, token);
                    var seeded = new
                    {
                        owner = ownerName,
                        noteId = noteId.ToString("D"),
                        versionId = seededVersionId.ToString("D"),
                        baseVersionId = baseVersionId?.ToString("D"),
                        blockId = hashes.BlockId,
                        kind,
                        revision,
                        createdAtMillis = createdAt,
                        updatedAtMillis = hasUpdatedAt ? updatedAt : (long?)null,
                        title,
                        body,
                        summary,
                        overview,
                        tags,
                        inputSha256 = hashes.InputSha256,
                        noteSha256 = hashes.NoteSha256,
                        manifestSha256 = hashes.ManifestSha256,
                    };
                    lock (gate) seeds.Add(seeded);
                    WriteEvent(
                        $"search-seed owner={ownerName} note={noteId} version={seededVersionId} " +
                        $"base={baseVersionId?.ToString("D") ?? "null"} revision={revision} kind={kind} " +
                        $"created={createdAt} updated={(hasUpdatedAt ? updatedAt.ToString() : "null")} " +
                        $"input={hashes.InputSha256}");
                    await context.Response.WriteAsJsonAsync(seeded);
                }
                catch (Exception error)
                {
                    WriteEvent($"search-seed-error owner={ownerName} note={noteId} error={error.GetType().Name}");
                    context.Response.StatusCode = 500;
                    await context.Response.WriteAsJsonAsync(new { error = error.Message });
                }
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
                lock (gate)
                {
                    eventFault.Arm(null);
                    nextFault = null; faultCount = 0; faultVersionId = null;
                    window?.TrySetResult(true); window = null; windowKey = null; failNextPage = false;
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
            var isCurrentRead = context.Request.Method == "GET" &&
                path.StartsWith("/api/v1/native-notes/", StringComparison.Ordinal) &&
                path.EndsWith("/current", StringComparison.Ordinal);
            var isPageTwo = context.Request.Method == "GET" && path == "/api/v1/search" &&
                context.Request.Query["page"].ToString() == "2";
            var failPage = false;
            lock (gate)
            {
                if (isCurrentRead) currentReads++;
                if (context.Request.Method == "GET" &&
                    path.StartsWith("/api/v1/native-notes/versions/", StringComparison.Ordinal) &&
                    path.Contains("/files/", StringComparison.Ordinal)) materialReads++;
                if (failNextPage && isPageTwo) { failNextPage = false; simulatedFailures++; failPage = true; }
            }
            if (failPage)
            {
                context.Response.StatusCode = 503;
                await context.Response.WriteAsJsonAsync(new { code = 50301, message = "Synthetic isolated page outage" });
                return;
            }
            using var request = new HttpRequestMessage(new HttpMethod(context.Request.Method), "http://localhost" + context.Request.Path + context.Request.QueryString);
            if (context.Request.ContentLength is > 0 || context.Request.Headers.ContainsKey("Transfer-Encoding")) request.Content = new StreamContent(context.Request.Body);
            foreach (var header in context.Request.Headers)
                if (header.Key is not ("Host" or "Transfer-Encoding"))
                    if (!request.Headers.TryAddWithoutValidation(header.Key, header.Value.ToArray())) request.Content?.Headers.TryAddWithoutValidation(header.Key, header.Value.ToArray());
            using var response = await upstream.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, context.RequestAborted);
            Task? releaseRead = null;
            lock (gate)
            {
                if (window != null && response.IsSuccessStatusCode &&
                    ((windowKey == "second-page" && isPageTwo) || (windowKey == "current-note" && isCurrentRead)))
                {
                    heldReads++;
                    windowKey = null;
                    releaseRead = window.Task;
                }
            }
            if (releaseRead != null)
            {
                await releaseRead.WaitAsync(TimeSpan.FromSeconds(90));
                lock (gate) completedWindows++;
            }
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

    // The actual task, event and note providers stay registered. Only the armed event query fails once.
    private sealed class OneShotEventFailure : ISearchProvider
    {
        private string? query;
        public string Domain => "event";
        public void Arm(string? value) => Interlocked.Exchange(ref query, value);

        public Task<SearchProviderResponse> SearchAsync(SearchProviderQuery request, CancellationToken ct)
        {
            var armed = Volatile.Read(ref query);
            if (armed != null && string.Equals(armed, request.RawQuery, StringComparison.Ordinal) &&
                ReferenceEquals(Interlocked.CompareExchange(ref query, null, armed), armed))
                throw new IOException("Isolated one-shot event search failure");
            return Task.FromResult(new SearchProviderResponse(Domain, 0, Array.Empty<SearchResult>()));
        }
    }

    private static async Task<object> SeedWebContinuationAsync(
        WebApplicationFactory<Program> factory, Guid owner, CancellationToken ct)
    {
        var fixture = Path.Combine(AppContext.BaseDirectory, "Fixtures", "notes", "web-continuation-v1");
        var input = await File.ReadAllTextAsync(Path.Combine(fixture, "input.json"), ct);
        var manifest = await File.ReadAllTextAsync(Path.Combine(fixture, "manifest.json"), ct);
        using var source = JsonDocument.Parse(input);
        using var metadata = JsonDocument.Parse(manifest);
        var note = source.RootElement.GetProperty("note");
        var noteId = note.GetProperty("id").GetGuid();
        var versionId = metadata.RootElement.GetProperty("versionId").GetGuid();
        var store = factory.Services.GetRequiredService<NoteMaterialUploadStore>();
        await store.BeginAsync(owner, new BeginNoteMaterialUploadRequest(versionId, noteId, null, input, manifest, true));
        var files = new List<object>();
        var index = 0;
        foreach (var descriptor in metadata.RootElement.GetProperty("files").EnumerateArray())
        {
            var relative = descriptor.GetProperty("path").GetString()!;
            var path = Path.GetFullPath(Path.Combine(fixture, relative));
            if (!path.StartsWith(fixture + Path.DirectorySeparatorChar, StringComparison.Ordinal))
                throw new InvalidDataException("Unexpected golden fixture path");
            var bytes = await File.ReadAllBytesAsync(path, ct);
            var digest = Convert.ToHexString(SHA256.HashData(bytes)).ToLowerInvariant();
            if (digest != descriptor.GetProperty("sha256").GetString())
                throw new InvalidDataException("Golden file differs from its manifest");
            await using var stream = new MemoryStream(bytes);
            await store.UploadPartAsync(owner, versionId, index++, 0, digest, stream, ct);
            files.Add(new { path = relative, sha256 = digest });
        }
        await store.CompleteAsync(owner, versionId);
        return new { noteId, versionId, title = note.GetProperty("title").GetString(),
            blocks = note.GetProperty("blocks").Clone(), files };
    }

    private static async Task<Guid> SeedPairedUserAsync(WebApplicationFactory<Program> factory)
    {
        using var scope = factory.Services.CreateScope();
        var db = scope.ServiceProvider.GetRequiredService<PimDbContext>();
        // Both isolated databases receive the same synthetic subject. Each server issues its own tokens.
        var user = new UserEntity
        {
            Id = Guid.Parse("a0400000-0000-4000-8000-000000000008"),
            Username = "notes-qa-alice", DisplayName = "notes-qa-alice",
            Email = "notes-qa-alice@example.invalid",
            PasswordHash = PasswordHasher.Hash(AuthRegistrationTestHost.DefaultPassword),
            Role = "user", IsActive = true
        };
        db.Users.Add(user);
        await db.SaveChangesAsync();
        return user.Id;
    }

    private static async Task<Guid> SeedLegacyTranscriptAsync(
        WebApplicationFactory<Program> factory, Guid owner, Guid versionId,
        int segmentIndex, string text)
    {
        var materials = factory.Services.GetRequiredService<NoteMaterialUploadStore>();
        var version = await materials.GetAsync(owner, versionId);
        var asrTasks = factory.Services.GetRequiredService<NoteAsrTaskStore>();
        var taskId = Guid.NewGuid();
        var steps = Enumerable.Range(0, 2).Select(index => new NoteAsrStep
        {
            Index = index,
            RecordingId = Guid.NewGuid(),
            RecordingSegment = 1,
            ChunkIndex = 1,
            FileIndex = 2 + index,
            Path = $"recordings/transcript-{index}.wav",
            Sha256 = new string('a', 64),
            SourceOffset = index * 16_000L,
            Samples = 16_000,
            Attempts = [new NoteAsrAttempt()]
        }).ToList();
        var state = await asrTasks.CreateAsync(owner,
            new StartNoteAsrRequest(taskId, owner, versionId,
                new Pim.Core.Ai.AiAsrDestinationConsent(Guid.NewGuid(), Guid.NewGuid(),
                    "https://example.invalid/v1/asr", "synthetic", "1", true), "auto"),
            version, steps, default);
        var logId = Guid.NewGuid();
        using (var scope = factory.Services.CreateScope())
        {
            var db = scope.ServiceProvider.GetRequiredService<PimDbContext>();
            db.AiRequestLogs.Add(new AiRequestLogEntity
            {
                Id = logId,
                UserId = owner,
                Module = "notes",
                Purpose = "ai.asr-call",
                SourceObjectType = "native-note-asr-task",
                SourceObjectId = taskId.ToString("D"),
                ClientRequestId = state.Steps[segmentIndex].Current.RequestId,
                Status = "succeeded",
                ResponseText = text,
                Provider = "local"
            });
            await db.SaveChangesAsync();
        }
        await asrTasks.UpdateAsync(owner, taskId, current =>
        {
            current.Steps[segmentIndex].Current.Status = "Succeeded";
            current.Steps[segmentIndex].Current.LogId = logId;
        }, default);
        return taskId;
    }
}
