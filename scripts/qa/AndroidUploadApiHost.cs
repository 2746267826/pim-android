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
using Microsoft.Extensions.DependencyInjection.Extensions;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;
using Pim.Core.Exceptions;
using Pim.Core.Modules;
using Pim.Core.Notes;
using Pim.Infrastructure.Auth;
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
        var searchFaults = new SearchFaultState();
        await using var factory = AuthRegistrationTestHost.Create(AuthRegistrationTestHost.NewDbName("android-note-upload"))
            .WithWebHostBuilder(b => b.UseEnvironment("Test").UseSetting("DataProtection:KeysPath", Path.Combine(root, "keys"))
                .UseSetting("Jwt:PrivateKeyPath", Path.Combine(root, "missing-isolated-jwt.pem"))
                .UseSetting("NativeNotes:StorageRoot", Path.Combine(root, "materials")).UseSetting("ManagedStorage:Root", Path.Combine(root, "binary")))
            .WithWebHostBuilder(b => b.ConfigureServices(services =>
            {
                services.AddSingleton(searchFaults);
                services.AddSingleton<ILoggerProvider>(new SearchServiceLogProvider(searchFaults));
                // Program.cs installs Serilog as the host logger and UseSerilog() ignores
                // Microsoft.Extensions.Logging providers unless WriteTo.Providers() is used.
                // Start a hosted service so the already-configured static Serilog logger is
                // wrapped only after Program.cs has assigned it.
                services.AddSingleton<IHostedService>(new SearchLogCaptureHostedService(searchFaults));
                // The host's only search domain is native notes. Keep the real provider,
                // but let a one-shot isolated test fault pass through RunDomainAsync.
                services.RemoveAll<ISearchProvider>();
                services.AddScoped<NoteSearchProvider>();
                services.AddScoped<ISearchProvider>(provider => new FaultInjectingSearchProvider(
                    provider.GetRequiredService<NoteSearchProvider>(),
                    provider.GetRequiredService<SearchFaultState>(),
                    provider.GetRequiredService<ICurrentUserService>()));
            }));
        var users = new Dictionary<string, Guid>(StringComparer.Ordinal)
        {
            ["notes-qa-root"] = await AuthRegistrationTestHost.SeedUserAsync(factory, "notes-qa-root", "admin"),
            ["notes-qa-alice"] = await AuthRegistrationTestHost.SeedUserAsync(factory, "notes-qa-alice", "user"),
            ["notes-qa-bob"] = await AuthRegistrationTestHost.SeedUserAsync(factory, "notes-qa-bob", "user"),
            ["notes-qa-carol"] = await AuthRegistrationTestHost.SeedUserAsync(factory, "notes-qa-carol", "user"),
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
        var nativeNoteReads = new List<object>();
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
                    searches, seeds, nativeNoteReads,
                    searchFaults = searchFaults.Snapshot(),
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
            IReadOnlyList<string>? tags,
            IReadOnlyList<SeededBlock>? blocks)
        {
            var blockId = blocks is { Count: > 0 } ? blocks[0].Id : Guid.NewGuid().ToString("D");
            var noteBlocks = blocks is { Count: > 0 }
                ? blocks.Select(block => (object)new { id = block.Id, kind = block.Kind, text = block.Text }).ToArray()
                : new object[] { new { id = blockId, kind = "markdown", text = body } };
            var note = new Dictionary<string, object?>
            {
                ["schemaVersion"] = 1,
                ["id"] = noteId.ToString("D"),
                ["title"] = title,
                ["revision"] = revision,
                ["createdAtMillis"] = createdAtMillis,
                ["blocks"] = noteBlocks,
            };
            if (updatedAtMillis is { } updatedAt) note["updatedAtMillis"] = updatedAt;
            if (!string.IsNullOrWhiteSpace(summary)) note["summary"] = summary;
            if (!string.IsNullOrWhiteSpace(overview)) note["overview"] = overview;
            if (tags is { Count: > 0 }) note["tags"] = tags;
            var noteJson = JsonSerializer.Serialize(note);
            var markdown = blocks is { Count: > 0 }
                ? string.Join("\n\n", blocks.Where(block => block.Kind == "markdown").Select(block => block.Text))
                : body;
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
                var blocksJson = context.Request.Query["blocks"].ToString();
                IReadOnlyList<SeededBlock>? blocks = null;
                if (!string.IsNullOrWhiteSpace(blocksJson))
                {
                    using var document = JsonDocument.Parse(blocksJson);
                    blocks = document.RootElement.EnumerateArray().Select(block => new SeededBlock(
                        block.GetProperty("id").GetString() ?? "",
                        TextOrNull(block, "kind") ?? "markdown",
                        block.GetProperty("text").GetString() ?? "")).ToArray();
                    if (blocks.Count == 0 || blocks.Any(block =>
                            !Guid.TryParse(block.Id, out _) ||
                            block.Kind != "markdown"))
                        throw new InvalidOperationException("blocks must be markdown with GUID identities");
                    if (blocks.Select(block => block.Id).Distinct().Count() != blocks.Count)
                        throw new InvalidOperationException("block ids must be unique");
                    body = string.Join("\n\n", blocks.Select(block => block.Text));
                }
                try
                {
                    var hashes = await WriteNoteAsync(factory, owner, noteId, seededVersionId, baseVersionId,
                        revision, createdAt, hasUpdatedAt ? updatedAt : null, title, body, summary, overview, tags, blocks);
                    var seeded = new
                    {
                        owner = ownerName,
                        noteId = noteId.ToString("D"),
                        versionId = seededVersionId.ToString("D"),
                        baseVersionId = baseVersionId?.ToString("D"),
                        blockId = hashes.BlockId,
                        blockIds = blocks?.Select(block => block.Id).ToArray(),
                        blockTexts = blocks?.Select(block => block.Text).ToArray(),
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
                    nextFault = null; faultCount = 0; faultVersionId = null;
                    pending = holdGate; holdVersionId = null; holdGate = null;
                    WriteEvent("reset");
                }
                // Never leave a request parked for the full timeout when the owning case ends.
                pending?.TrySetResult(true);
                searchFaults.Reset();
                await context.Response.WriteAsync("reset"); return;
            }
            if (path == "/__qa/search-fault")
            {
                var owner = context.Request.Query["owner"].ToString();
                var query = context.Request.Query["query"].ToString();
                if (!users.TryGetValue(owner, out var ownerId) || string.IsNullOrWhiteSpace(query))
                {
                    context.Response.StatusCode = 400;
                    await context.Response.WriteAsJsonAsync(new { error = "known owner and query are required" });
                    return;
                }
                var kind = context.Request.Query["kind"].ToString();
                if (kind is not ("business-error" or "proxy-503" or "proxy-timeout" or "proxy-garbage"))
                {
                    context.Response.StatusCode = 400;
                    await context.Response.WriteAsJsonAsync(new { error = "unsupported search fault" });
                    return;
                }
                var page = int.TryParse(context.Request.Query["page"].ToString(), out var requestedPage)
                    ? requestedPage
                    : (int?)null;
                var count = int.TryParse(context.Request.Query["count"].ToString(), out var requestedCount) &&
                    requestedCount > 0
                    ? requestedCount
                    : 1;
                var correlation = context.Request.Query["correlation"].ToString() is { Length: > 0 } supplied
                    ? supplied
                    : Guid.NewGuid().ToString("N");
                var armed = searchFaults.Arm(kind, owner, ownerId, query, page, count, correlation);
                WriteEvent($"search-fault armed id={armed.Id} kind={kind} owner={owner} page={page?.ToString() ?? "*"} count={count}");
                await context.Response.WriteAsJsonAsync(armed);
                return;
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
            if (path == "/__qa/device-log" && context.Request.Method == "POST")
            {
                using var reader = new StreamReader(context.Request.Body);
                var body = await reader.ReadToEndAsync();
                try
                {
                    searchFaults.RecordDeviceLog(body);
                }
                catch (JsonException)
                {
                    context.Response.StatusCode = 400;
                    await context.Response.WriteAsJsonAsync(new { error = "structured log row must be JSON" });
                    return;
                }
                WriteEvent("device-log archived");
                await context.Response.WriteAsync("ok");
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
            if (path == "/api/v1/search" && context.Request.Method == "GET")
            {
                var query = context.Request.Query["q"].ToString();
                var page = int.TryParse(context.Request.Query["page"].ToString(), out var requestedPage)
                    ? requestedPage
                    : 1;
                var proxyFault = searchFaults.TakeProxy(query, page);
                if (proxyFault != null)
                {
                    searchFaults.RecordProxyAttempt(proxyFault, page,
                        context.Request.Headers.Authorization.ToString()
                            .StartsWith("Bearer ", StringComparison.Ordinal));
                    WriteEvent($"search-proxy-fault id={proxyFault.Id} kind={proxyFault.Kind} page={page}");
                    if (proxyFault.Kind == "proxy-503")
                    {
                        context.Response.StatusCode = 503;
                        context.Response.Headers["X-Correlation-Id"] = proxyFault.CorrelationId;
                        await context.Response.WriteAsJsonAsync(new
                        {
                            code = 503,
                            data = (object?)null,
                            message = "隔离回环代理注入的第二页 503",
                            timestamp = DateTimeOffset.UtcNow,
                        });
                        return;
                    }
                    if (proxyFault.Kind == "proxy-garbage")
                    {
                        context.Response.StatusCode = 200;
                        context.Response.ContentType = "application/json";
                        await context.Response.WriteAsync("""{"code":0,"data":""");
                        return;
                    }
                    try
                    {
                        await Task.Delay(TimeSpan.FromSeconds(70), context.RequestAborted);
                    }
                    catch (OperationCanceledException)
                    {
                        searchFaults.RecordProxyClientsDisconnected(proxyFault, page);
                        return;
                    }
                    context.Response.StatusCode = 504;
                    context.Response.Headers["X-Correlation-Id"] = proxyFault.CorrelationId;
                    await context.Response.WriteAsJsonAsync(new
                    {
                        code = 504,
                        data = (object?)null,
                        message = "隔离回环代理注入的首次无响应",
                        timestamp = DateTimeOffset.UtcNow,
                    });
                    return;
                }
            }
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
            var isNativeNoteList = path == "/api/v1/native-notes" && context.Request.Method == "GET";
            var isNativeNoteCurrent = context.Request.Method == "GET" &&
                path.StartsWith("/api/v1/native-notes/", StringComparison.Ordinal) &&
                path.EndsWith("/current", StringComparison.Ordinal);
            if (isNativeNoteList || isNativeNoteCurrent)
            {
                var bytes = await response.Content.ReadAsByteArrayAsync(context.RequestAborted);
                var errorCode = (int?)null;
                string? errorMessage = null;
                var total = (int?)null;
                var offset = (int?)null;
                object? upload = null;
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
                            if (JsonOrNull(data, "total") is { } totalValue &&
                                totalValue.ValueKind == JsonValueKind.Number && totalValue.TryGetInt32(out var parsedTotal))
                                total = parsedTotal;
                            if (JsonOrNull(data, "offset") is { } offsetValue &&
                                offsetValue.ValueKind == JsonValueKind.Number && offsetValue.TryGetInt32(out var parsedOffset))
                                offset = parsedOffset;
                            if (JsonOrNull(data, "items") is { } itemArray &&
                                itemArray.ValueKind == JsonValueKind.Array)
                            {
                                items = itemArray.EnumerateArray().Select(item => (object)new
                                {
                                    noteId = TextOrNull(item, "noteId"),
                                    title = TextOrNull(item, "title"),
                                    currentVersionId = TextOrNull(item, "currentVersionId"),
                                    hasConflict = JsonOrNull(item, "hasConflict") is { } conflict &&
                                        conflict.ValueKind is JsonValueKind.True or JsonValueKind.False &&
                                        conflict.GetBoolean(),
                                    createdAt = TextOrNull(item, "createdAt"),
                                    lastModifiedAt = TextOrNull(item, "lastModifiedAt"),
                                }).ToArray();
                            }
                            if (JsonOrNull(data, "upload") is { } versionUpload &&
                                versionUpload.ValueKind == JsonValueKind.Object)
                            {
                                upload = new
                                {
                                    noteId = TextOrNull(versionUpload, "noteId"),
                                    versionId = TextOrNull(versionUpload, "versionId"),
                                    baseVersionId = TextOrNull(versionUpload, "baseVersionId"),
                                    phase = TextOrNull(versionUpload, "phase"),
                                    isCurrent = JsonOrNull(versionUpload, "isCurrent") is { } current &&
                                        current.ValueKind is JsonValueKind.True or JsonValueKind.False &&
                                        current.GetBoolean(),
                                    hasConflict = JsonOrNull(versionUpload, "hasConflict") is { } uploadConflict &&
                                        uploadConflict.ValueKind is JsonValueKind.True or JsonValueKind.False &&
                                        uploadConflict.GetBoolean(),
                                };
                            }
                        }
                    }
                    catch (JsonException error)
                    {
                        WriteEvent($"native-note-parse-error {error.GetType().Name}");
                    }
                }
                var correlation = response.Headers.TryGetValues("X-Correlation-Id", out var values)
                    ? values.FirstOrDefault()
                    : null;
                var read = new
                {
                    kind = isNativeNoteList ? "list" : "current",
                    path,
                    query = context.Request.QueryString.ToString(),
                    status = (int)response.StatusCode,
                    authenticated = context.Request.Headers.Authorization.ToString()
                        .StartsWith("Bearer ", StringComparison.Ordinal),
                    correlationId = correlation,
                    errorCode,
                    errorMessage,
                    total,
                    offset,
                    items,
                    upload,
                    bodyPrefix = (int)response.StatusCode == 200
                        ? null
                        : Encoding.UTF8.GetString(bytes, 0, Math.Min(bytes.Length, 800)),
                };
                lock (gate) nativeNoteReads.Add(read);
                WriteEvent(
                    $"native-note-{read.kind} path={path} status={(int)response.StatusCode} " +
                    $"auth={read.authenticated} total={total?.ToString() ?? "null"} " +
                    $"items={items.Length} error={errorCode?.ToString() ?? "null"}");
                context.Response.StatusCode = (int)response.StatusCode;
                foreach (var header in response.Headers.Concat(response.Content.Headers))
                    if (header.Key is not ("Transfer-Encoding" or "Content-Length"))
                        context.Response.Headers[header.Key] = header.Value.ToArray();
                await context.Response.Body.WriteAsync(bytes, context.RequestAborted);
                return;
            }
            if (path == "/api/v1/search" && context.Request.Method == "GET")
            {
                var bytes = await response.Content.ReadAsByteArrayAsync(context.RequestAborted);
                object? revision = null;
                var totalCount = (int?)null;
                var errorCode = (int?)null;
                string? errorMessage = null;
                var items = Array.Empty<object>();
                object? groupFailure = null;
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
                            if (JsonOrNull(data, "groups") is { } groups &&
                                groups.ValueKind == JsonValueKind.Array)
                            {
                                var note = groups.EnumerateArray().FirstOrDefault(group =>
                                    TextOrNull(group, "domain") == "note");
                                if (note.ValueKind == JsonValueKind.Object &&
                                    JsonOrNull(note, "failure") is { } failure &&
                                    failure.ValueKind == JsonValueKind.Object)
                                {
                                    groupFailure = new
                                    {
                                        code = TextOrNull(failure, "code"),
                                        message = TextOrNull(failure, "message"),
                                        correlationId = TextOrNull(failure, "correlationId"),
                                        retryable = JsonOrNull(failure, "retryable") is { } retryable &&
                                            retryable.ValueKind is JsonValueKind.True or JsonValueKind.False &&
                                            retryable.GetBoolean(),
                                        source = "actual-test-api-run-domain",
                                    };
                                }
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
                    groupFailure,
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

    private sealed record SeededBlock(string Id, string Kind, string Text);
}

internal sealed record SearchFaultReceipt(
    string Id,
    string Kind,
    string Owner,
    int? Page,
    int Count,
    string CorrelationId);

internal sealed class SearchFaultSpec(
    string id,
    string kind,
    string owner,
    Guid ownerId,
    string query,
    int? page,
    int remaining,
    string correlationId)
{
    public string Id { get; } = id;
    public string Kind { get; } = kind;
    public string Owner { get; } = owner;
    public Guid OwnerId { get; } = ownerId;
    internal string Query { get; } = query;
    public int? Page { get; } = page;
    public int Remaining { get; set; } = remaining;
    public string CorrelationId { get; } = correlationId;
}

internal sealed class SearchFaultState
{
    private readonly object gate = new();
    private readonly List<SearchFaultSpec> faults = [];
    private readonly List<object> proxyAttempts = [];
    private readonly List<object> proxyDisconnects = [];
    private readonly List<object> businessAttempts = [];
    private readonly List<object> serviceLogs = [];
    private readonly List<object> deviceLogs = [];

    public SearchFaultReceipt Arm(
        string kind,
        string owner,
        Guid ownerId,
        string query,
        int? page,
        int count,
        string correlationId)
    {
        var id = Guid.NewGuid().ToString("N");
        lock (gate)
        {
            faults.Add(new SearchFaultSpec(id, kind, owner, ownerId, query, page, count, correlationId));
        }
        return new SearchFaultReceipt(id, kind, owner, page, count, correlationId);
    }

    public SearchFaultSpec? TakeProxy(string query, int page)
        => Take(fault => fault.Kind.StartsWith("proxy-", StringComparison.Ordinal) &&
            fault.Query == query && (fault.Page == null || fault.Page == page));

    public SearchFaultSpec? TakeBusiness(Guid? ownerId, string query)
        => ownerId is null
            ? null
            : Take(fault => fault.Kind == "business-error" &&
                fault.OwnerId == ownerId && fault.Query == query);

    private SearchFaultSpec? Take(Func<SearchFaultSpec, bool> match)
    {
        lock (gate)
        {
            var fault = faults.FirstOrDefault(fault => fault.Remaining > 0 && match(fault));
            if (fault == null) return null;
            fault.Remaining--;
            if (fault.Remaining == 0) faults.Remove(fault);
            return fault;
        }
    }

    public void RecordProxyAttempt(SearchFaultSpec fault, int page, bool authenticated)
    {
        lock (gate)
        {
            proxyAttempts.Add(new
            {
                faultId = fault.Id,
                kind = fault.Kind,
                page,
                authenticated,
                correlationId = fault.CorrelationId,
                source = "isolated-loopback-proxy",
                observedAt = DateTimeOffset.UtcNow,
            });
        }
    }

    public void RecordProxyClientsDisconnected(SearchFaultSpec fault, int page)
    {
        lock (gate)
        {
            proxyDisconnects.Add(new
            {
                faultId = fault.Id,
                page,
                source = "isolated-loopback-proxy",
                observedAt = DateTimeOffset.UtcNow,
            });
        }
    }

    public void RecordBusinessAttempt(SearchFaultSpec fault, Guid ownerId)
    {
        lock (gate)
        {
            businessAttempts.Add(new
            {
                faultId = fault.Id,
                ownerId,
                code = "50301",
                source = "actual-test-api-search-provider",
                observedAt = DateTimeOffset.UtcNow,
            });
        }
    }

    public void RecordServiceLog(
        string category,
        string level,
        string message,
        string? exceptionType,
        string? exceptionMessage)
    {
        lock (gate)
        {
            serviceLogs.Add(new
            {
                category,
                level,
                message,
                exceptionType,
                exceptionMessage,
                observedAt = DateTimeOffset.UtcNow,
            });
        }
    }

    public void RecordDeviceLog(string rawJson)
    {
        using var document = JsonDocument.Parse(rawJson);
        var row = document.RootElement.Clone();
        lock (gate)
        {
            deviceLogs.Add(new
            {
                source = "android-structured-log",
                row,
                observedAt = DateTimeOffset.UtcNow,
            });
        }
    }

    public object Snapshot()
    {
        lock (gate)
        {
            return new
            {
                armed = faults.Select(fault => new
                {
                    fault.Id,
                    fault.Kind,
                    fault.Owner,
                    fault.Page,
                    fault.Remaining,
                    fault.CorrelationId,
                }).ToArray(),
                proxyAttempts,
                proxyDisconnects,
                businessAttempts,
                serviceLogs,
                deviceLogs,
            };
        }
    }

    public void Reset()
    {
        lock (gate)
        {
            faults.Clear();
        }
    }
}

internal sealed class FaultInjectingSearchProvider(
    NoteSearchProvider inner,
    SearchFaultState faults,
    ICurrentUserService currentUser) : ISearchProvider
{
    public string Domain => inner.Domain;

    public async Task<SearchProviderResponse> SearchAsync(
        SearchProviderQuery query,
        CancellationToken ct)
    {
        var owner = currentUser.UserId;
        var fault = faults.TakeBusiness(owner, query.RawQuery);
        if (fault != null)
        {
            if (owner is { } ownerId) faults.RecordBusinessAttempt(fault, ownerId);
            // RunDomainAsync is the production boundary that assigns the business code,
            // correlation id and service log entry.
            throw new DomainException(50301, "测试环境笔记搜索暂时不可用");
        }
        return await inner.SearchAsync(query, ct);
    }
}

internal sealed class SearchServiceLogProvider(SearchFaultState faults) : ILoggerProvider
{
    public ILogger CreateLogger(string categoryName) => new SearchServiceLogger(categoryName, faults);

    public void Dispose()
    {
    }

    private sealed class SearchServiceLogger(
        string category,
        SearchFaultState faults) : ILogger
    {
        public IDisposable? BeginScope<TState>(TState state) where TState : notnull => null;

        public bool IsEnabled(LogLevel logLevel)
            => category == "Pim.Api.Search" && logLevel >= LogLevel.Warning;

        public void Log<TState>(
            LogLevel logLevel,
            EventId eventId,
            TState state,
            Exception? exception,
            Func<TState, Exception?, string> formatter)
        {
            if (!IsEnabled(logLevel)) return;
            faults.RecordServiceLog(
                category,
                logLevel.ToString(),
                formatter(state, exception),
                exception?.GetType().FullName,
                exception?.Message);
        }
    }
}

internal sealed class SearchLogCaptureHostedService(SearchFaultState faults) : IHostedService
{
    public Task StartAsync(CancellationToken cancellationToken)
    {
        // SerilogLoggerFactory holds a null logger and resolves Log.Logger when the endpoint
        // creates its category logger per request. Wrapping the static logger at host start
        // therefore captures RunDomainAsync without changing the real API logging pipeline.
        var existing = Serilog.Log.Logger;
        Serilog.Log.Logger = new Serilog.LoggerConfiguration()
            .MinimumLevel.Verbose()
            .WriteTo.Sink(new SearchLogForwardingSink(existing, faults))
            .CreateLogger();
        return Task.CompletedTask;
    }

    public Task StopAsync(CancellationToken cancellationToken) => Task.CompletedTask;
}

internal sealed class SearchLogForwardingSink(
    Serilog.ILogger inner,
    SearchFaultState faults) : Serilog.Core.ILogEventSink
{
    public void Emit(Serilog.Events.LogEvent logEvent)
    {
        if (logEvent.Level >= Serilog.Events.LogEventLevel.Warning &&
            logEvent.Properties.TryGetValue("SourceContext", out var source) &&
            source is Serilog.Events.ScalarValue { Value: string category } &&
            category == "Pim.Api.Search")
        {
            faults.RecordServiceLog(
                category,
                logEvent.Level.ToString(),
                logEvent.RenderMessage(),
                logEvent.Exception?.GetType().FullName,
                logEvent.Exception?.Message);
        }
        inner.Write(logEvent);
    }
}
