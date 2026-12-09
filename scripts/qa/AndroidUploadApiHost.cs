using System.Net.Http.Json;
using System.Security.Cryptography;
using System.Text.Json;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Mvc.Testing;
using Microsoft.Extensions.Logging;
using Pim.UnitTests.Api;
using Xunit;

namespace Pim.UnitTests.Notes;

// The unchanged dispatch workflow installs this file into its ephemeral checkout of pim-api.
public sealed class TemporaryAndroidUploadHostTests
{
    private const string User = "calendar-qa";
    private const string First = "2026-02-01T16:00:00Z";
    private const string Second = "2026-03-01T16:00:00Z";
    private const string Third = "2026-03-29T16:00:00Z";

    [Fact]
    public async Task ServeCalendarFromThePublishedApi()
    {
        var root = Environment.GetEnvironmentVariable("PIM_ANDROID_UPLOAD_QA_ROOT")!;
        Directory.CreateDirectory(root);
        await using var factory = AuthRegistrationTestHost.Create(AuthRegistrationTestHost.NewDbName("l05-calendar"))
            .WithWebHostBuilder(b => b.UseEnvironment("Test")
                .UseSetting("Jwt:PrivateKeyPath", Path.Combine(root, "absent.pem"))
                .ConfigureLogging(logging => logging.ClearProviders()));
        var password = Convert.ToHexString(RandomNumberGenerator.GetBytes(24));
        var session = await AuthRegistrationTestHost.SeedAndLoginAsync(factory, User, password: password);
        using var seedClient = AuthRegistrationTestHost.Authed(factory, session.AccessToken);
        var fixture = await SeedAndCheckCalendar(seedClient);
        await File.WriteAllTextAsync(Path.Combine(root, "fixture.json"), JsonSerializer.Serialize(fixture));

        using var upstream = factory.CreateClient(new WebApplicationFactoryClientOptions { AllowAutoRedirect = false });
        var builder = WebApplication.CreateBuilder();
        builder.Logging.ClearProviders();
        builder.WebHost.UseUrls("http://127.0.0.1:0");
        await using var app = builder.Build();
        var gate = new object();
        var reads = new List<object>();
        var layerReads = new List<object>();
        var ui = new List<JsonElement>();
        var completedCases = new List<object>();
        string? testCase = null;
        string? armed = null;
        TaskCompletionSource<bool>? pending = null;
        int held = 0, released = 0, faults = 0;
        object Summary()
        {
            lock (gate) return new { database = "EF Core InMemory", testCase, completedCases = completedCases.ToArray(),
                reads = reads.ToArray(), layerReads = layerReads.ToArray(), ui = ui.ToArray(), held, released, faults };
        }
        app.Run(async context =>
        {
            var path = context.Request.Path.Value;
            if (path == "/__qa/summary") { await context.Response.WriteAsJsonAsync(Summary()); return; }
            if (path == "/__qa/fixture") { await context.Response.WriteAsJsonAsync(fixture); return; }
            if (path == "/__qa/observation")
            {
                var value = JsonSerializer.Deserialize<JsonElement>(context.Request.Query["data"].ToString());
                lock (gate) ui.Add(value);
                await context.Response.WriteAsJsonAsync(new { recorded = true });
                return;
            }
            if (path == "/__qa/device-login") { await context.Response.WriteAsJsonAsync(new { username = User, password }); return; }
            if (path == "/__qa/window")
            {
                var action = context.Request.Query["action"].ToString();
                lock (gate)
                {
                    if (action is "hold" or "fail" or "fail-layer" or "hold-layer") armed = action;
                    else if (action is "release" or "reset")
                    {
                        pending?.TrySetResult(true);
                        pending = null;
                        armed = null;
                        if (action == "reset")
                        {
                            if (testCase != null) completedCases.Add(new { testCase, reads = reads.ToArray(),
                                layerReads = layerReads.ToArray(), ui = ui.ToArray(), held, released, faults });
                            testCase = context.Request.Query["case"].ToString();
                            reads.Clear();
                            layerReads.Clear();
                            ui.Clear();
                            held = released = faults = 0;
                        }
                    }
                    else context.Response.StatusCode = 400;
                }
                await context.Response.WriteAsJsonAsync(new { action });
                return;
            }
            using var request = new HttpRequestMessage(new HttpMethod(context.Request.Method),
                "http://localhost" + context.Request.Path + context.Request.QueryString);
            if (context.Request.ContentLength > 0 || context.Request.Headers.ContainsKey("Transfer-Encoding"))
            {
                request.Content = new StreamContent(context.Request.Body);
            }
            foreach (var (key, value) in context.Request.Headers)
            {
                if (!request.Headers.TryAddWithoutValidation(key, value.ToArray()))
                    request.Content?.Headers.TryAddWithoutValidation(key, value.ToArray());
            }
            using var response = await upstream.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, context.RequestAborted);
            if (path == "/api/v1/calendar/layers" && context.Request.Method == "GET" && response.IsSuccessStatusCode)
            {
                var bytes = await response.Content.ReadAsByteArrayAsync();
                var window = JsonSerializer.Deserialize<JsonElement>(bytes).GetProperty("data");
                var start = DateTimeOffset.Parse(context.Request.Query["start"].ToString());
                Task? wait = null;
                var fail = false;
                lock (gate)
                {
                    if (start == DateTimeOffset.Parse(Second) && armed is "fail-layer" or "hold-layer")
                    {
                        if (armed == "fail-layer") { faults++; fail = true; }
                        else { pending = new(TaskCreationOptions.RunContinuationsAsynchronously); wait = pending.Task; held++; }
                        armed = null;
                    }
                    layerReads.Add(new { start, end = DateTimeOffset.Parse(context.Request.Query["end"].ToString()),
                        layers = context.Request.Query["layers"].ToString(), timezone = context.Request.Query["timezone"].ToString(),
                        outlookOnly = context.Request.Query["outlookOnly"].ToString(),
                        authenticated = request.Headers.Authorization?.Scheme == "Bearer", fail, held = wait != null,
                        rows = window.GetProperty("items").EnumerateArray().Select(x => new {
                            id = x.GetProperty("id").GetString(), objectId = x.GetProperty("objectId").GetGuid(),
                            layer = x.GetProperty("layer").GetString(), status = x.GetProperty("status").GetString(),
                            startsAt = x.GetProperty("startsAt").GetDateTimeOffset(), endsAt = x.GetProperty("endsAt").GetDateTimeOffset()
                        }).ToArray() });
                }
                if (wait != null) { await wait.WaitAsync(TimeSpan.FromSeconds(60)); lock (gate) released++; }
                if (fail)
                {
                    context.Response.StatusCode = 503;
                    await context.Response.WriteAsJsonAsync(new { code = 50301, message = "合成图层追加故障" });
                    return;
                }
            }
            if (path == "/api/v1/calendar/events" && context.Request.Method == "GET" && response.IsSuccessStatusCode)
            {
                // Buffer the real upstream response once. CopyToAsync below must still
                // deliver the identical body after the range and ids have been recorded.
                var bytes = await response.Content.ReadAsByteArrayAsync();
                var data = JsonSerializer.Deserialize<JsonElement>(bytes).GetProperty("data");
                var start = DateTimeOffset.Parse(context.Request.Query["start"].ToString());
                var end = DateTimeOffset.Parse(context.Request.Query["end"].ToString());
                var page = data.GetProperty("page").GetInt32();
                Task? wait = null;
                var fail = false;
                lock (gate)
                {
                    if (start == DateTimeOffset.Parse(Second) && page == 1 && armed is "hold" or "fail")
                    {
                        if (armed == "fail") { faults++; fail = true; }
                        if (armed == "hold")
                        {
                            pending = new(TaskCreationOptions.RunContinuationsAsynchronously);
                            wait = pending.Task;
                            held++;
                        }
                        armed = null;
                    }
                    reads.Add(new { start, end, page, totalPages = data.GetProperty("totalPages").GetInt32(),
                        ids = data.GetProperty("items").EnumerateArray().Select(x => x.GetProperty("id").GetString()).ToArray(),
                        authenticated = request.Headers.Authorization?.Scheme == "Bearer", fail, held = wait != null });
                }
                if (wait != null)
                {
                    await wait.WaitAsync(TimeSpan.FromSeconds(60));
                    lock (gate) released++;
                }
                if (fail)
                {
                    context.Response.StatusCode = 503;
                    await context.Response.WriteAsJsonAsync(new { code = 50301, message = "合成追加故障" });
                    return;
                }
            }
            context.Response.StatusCode = (int)response.StatusCode;
            foreach (var header in response.Headers.Concat(response.Content.Headers))
                if (header.Key is not ("Transfer-Encoding" or "Content-Length"))
                    context.Response.Headers[header.Key] = header.Value.ToArray();
            await response.Content.CopyToAsync(context.Response.Body, context.RequestAborted);
        });
        await app.StartAsync();
        await File.WriteAllTextAsync(Path.Combine(root, "ready.json"), JsonSerializer.Serialize(new { url = app.Urls.Single() }));
        var deadline = DateTime.UtcNow.AddHours(2);
        while (!File.Exists(Path.Combine(root, "stop")) && DateTime.UtcNow < deadline) await Task.Delay(500);
        await File.WriteAllTextAsync(Path.Combine(root, "summary.json"), JsonSerializer.Serialize(Summary()));
        await app.StopAsync();
    }

    private static async Task<object> SeedAndCheckCalendar(HttpClient client)
    {
        async Task<JsonElement> Data(HttpResponseMessage response)
        {
            using (response)
            {
                var text = await response.Content.ReadAsStringAsync();
                Assert.True(response.IsSuccessStatusCode, $"{response.RequestMessage?.RequestUri?.AbsolutePath}: {(int)response.StatusCode} {text}");
                return JsonSerializer.Deserialize<JsonElement>(text).GetProperty("data");
            }
        }
        const string api = "/api/v1/calendar/";
        var calendar = await Data(await client.PostAsJsonAsync(api + "calendars", new { name = "L05 隔离日历", color = "#1373AA" }));
        var calendarId = calendar.GetProperty("id").GetGuid();
        async Task<Guid> Event(string uid, string title, string dtStart, string dtEnd, string? rRule = null,
            string? allDayStartDate = null, string? allDayEndDateExclusive = null)
        {
            var e = await Data(await client.PostAsJsonAsync(api + "events", new { calendarId, uid, title, dtStart, dtEnd,
                rRule, timeZoneId = "Asia/Shanghai", isAllDay = allDayStartDate != null, allDayStartDate, allDayEndDateExclusive }));
            Assert.Equal(uid, e.GetProperty("uid").GetString());
            return e.GetProperty("id").GetGuid();
        }
        var carry = await Event("l05-carry", "L05 跨入事项", "2026-01-31T16:00:00Z", "2026-02-03T16:00:00Z",
            allDayStartDate: "2026-02-01", allDayEndDateExclusive: "2026-02-04");
        var left = await Event("l05-left", "L05 左边界已结束", "2026-02-01T15:00:00Z", First);
        var spanning = await Event("l05-span", "L05 跨窗计时", "2026-03-01T14:00:00Z", "2026-03-02T16:00:00Z");
        var next = await Event("l05-next", "L05 相邻窗口", Second, "2026-03-01T17:00:00Z");
        var midnight = await Event("l05-beijing", "北京零点读书", "2026-03-01T16:30:00Z", "2026-03-01T16:40:00Z");
        var monthSeries = await Event("l05-month-series", "巡检交接", "2026-09-06T16:00:00Z", "2026-09-09T16:00:00Z",
            "FREQ=WEEKLY;COUNT=2", "2026-09-07", "2026-09-10");
        var series = await Event("l05-series", "L05 三次组会", "2026-02-10T01:00:00Z", "2026-02-10T02:00:00Z", "FREQ=DAILY;COUNT=3");
        for (var i = 1; i <= 4; i++)
            await Event($"l05-page-{i}", $"L05 分页 {i}", $"2026-02-02T0{i}:15:00Z", $"2026-02-02T0{i}:30:00Z", "FREQ=DAILY;COUNT=26");

        async Task<JsonElement> Page(string from, string to, int page) =>
            await Data(await client.GetAsync($"{api}events?start={from}&end={to}&page={page}&pageSize=100"));
        var first = await Page(First, Second, 1);
        var last = await Page(First, Second, 2);
        var neighbour = await Page(Second, Third, 1);
        var firstRows = first.GetProperty("items").EnumerateArray().Concat(last.GetProperty("items").EnumerateArray()).ToArray();
        var firstIds = firstRows.Select(x => x.GetProperty("id").GetGuid()).ToArray();
        var nextIds = neighbour.GetProperty("items").EnumerateArray().Select(x => x.GetProperty("id").GetGuid()).ToArray();
        Assert.Equal(109, firstIds.Distinct().Count());
        Assert.Equal(2, first.GetProperty("totalPages").GetInt32());
        Assert.Equal(9, last.GetProperty("items").GetArrayLength());
        Assert.Contains(carry, firstIds);
        Assert.DoesNotContain(left, firstIds);
        Assert.DoesNotContain(next, firstIds);
        Assert.Equal(new[] { spanning, next, midnight }, nextIds);
        var month = await Page("2026-08-30T16:00:00Z", "2026-10-04T16:00:00Z", 1);
        var monthOccurrences = month.GetProperty("items").EnumerateArray()
            .Where(x => x.GetProperty("uid").GetString() == "l05-month-series")
            .Select(x => new { id = x.GetProperty("id").GetGuid(), master = x.GetProperty("seriesMasterId").GetGuid(),
                recurrence = x.GetProperty("recurrenceId").GetDateTimeOffset(), first = x.GetProperty("allDayStartDate").GetString(),
                endExclusive = x.GetProperty("allDayEndDateExclusive").GetString() }).ToArray();
        Assert.Equal(new[] { "2026-09-07", "2026-09-14" }, monthOccurrences.Select(x => x.first));
        Assert.Equal(new[] { "2026-09-10", "2026-09-17" }, monthOccurrences.Select(x => x.endExclusive));
        Assert.All(monthOccurrences, x => Assert.Equal(monthSeries, x.master));
        Assert.Equal(2, monthOccurrences.Select(x => x.id).Distinct().Count());
        var occurrences = firstRows.Where(x => x.GetProperty("uid").GetString() == "l05-series")
            .Select(x => new { id = x.GetProperty("id").GetGuid(), start = x.GetProperty("dtStart").GetDateTimeOffset(),
                master = x.GetProperty("seriesMasterId").GetGuid(), recurrence = x.GetProperty("recurrenceId").GetString() }).ToArray();
        Assert.Equal(3, occurrences.Select(x => x.id).Distinct().Count());
        for (var i = 0; i < occurrences.Length; i++)
        {
            var expected = DateTimeOffset.Parse("2026-02-10T01:00:00Z").AddDays(i);
            Assert.Equal(expected, occurrences[i].start);
            Assert.Equal(expected, DateTimeOffset.Parse(occurrences[i].recurrence!));
            Assert.Equal(series, occurrences[i].master);
        }

        var task = await Data(await client.PostAsJsonAsync(api + "tasks", new { title = "L05 跨窗计划",
            dtStart = "2026-03-01T14:00:00Z", plannedEnd = "2026-03-02T16:00:00Z", priority = 3 }));
        var taskId = task.GetProperty("id").GetGuid();
        var plan = await Data(await client.PostAsJsonAsync($"{api}tasks/{taskId}/segments", new {
            startsAt = "2026-03-01T14:00:00Z", endsAt = "2026-03-02T16:00:00Z", status = "planned", source = "manual" }));
        var planId = plan.GetProperty("id").GetGuid();
        var segment = await Data(await client.PostAsJsonAsync($"{api}tasks/{taskId}/segments", new {
            startsAt = "2026-03-01T15:00:00Z", endsAt = "2026-03-01T17:00:00Z", status = "completed", source = "manual" }));
        var segmentId = segment.GetProperty("id").GetGuid();
        var planned = await Data(await client.GetAsync($"{api}tasks?plannedFrom={Second}&plannedTo={Third}&page=1&pageSize=100"));
        Assert.Empty(planned.GetProperty("items").EnumerateArray());
        var segments = await Data(await client.GetAsync($"{api}tasks/{taskId}/segments"));
        Assert.Contains(segments.EnumerateArray(), x => x.GetProperty("id").GetGuid() == planId);
        Assert.Contains(segments.EnumerateArray(), x => x.GetProperty("id").GetGuid() == segmentId);
        var layerWindows = new List<object>();
        foreach (var (from, to) in new[] { (First, Second), (Second, Third) })
        {
            var layers = await Data(await client.GetAsync($"{api}layers?start={from}&end={to}&layers=task-segments"));
            var rows = layers.GetProperty("items").EnumerateArray().ToArray();
            Assert.Contains(rows, x => x.GetProperty("objectId").GetGuid() == planId &&
                x.GetProperty("layer").GetString() == "task-segments" && x.GetProperty("status").GetString() == "planned");
            Assert.Contains(rows, x => x.GetProperty("objectId").GetGuid() == segmentId &&
                x.GetProperty("layer").GetString() == "task-segments" && x.GetProperty("status").GetString() == "completed");
            layerWindows.Add(new { from, to, rows });
        }
        return new { carry, spanning, next, left, series, occurrences, midnight, monthSeries, monthOccurrences,
            taskId, planId, segmentId, firstIds, nextIds, layerWindows,
            plannedStartFilterCount = planned.GetProperty("totalCount").GetInt32(), perTaskSegmentCount = segments.GetArrayLength(),
            firstPages = 2, firstCount = firstIds.Length, mergedCount = firstIds.Union(nextIds).Count() };
    }
}
