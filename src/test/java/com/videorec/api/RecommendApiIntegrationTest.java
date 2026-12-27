package com.videorec.api;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end API tests against the checked-in 30-video fixture and its fixed clock
 * (2027-01-15T08:00:00Z). They exercise the real controller -> service -> recall -> rank ->
 * rerank -> H2 chain; deterministic fixture data makes the expected id order exact.
 *
 * <p>The mutation tests (report / rec-log assertions) run last via {@code @Order}.</p>
 *
 * <p><b>中文学习说明：</b>这是“从 HTTP 到数据库”的端到端测试：真实 Spring 上下文 + 随机端口 +
 * 真实的 controller → service → recall → rank → rerank → H2 链路，加上仓库里提交的 30 视频夹具，
 * 不 mock 推荐链路。夹具固定时钟（2027-01-15T08:00:00Z）与确定性数据让“精确 id 顺序”可断言；
 * 写操作测试用 {@code @Order} 排在只读测试之后，避免上报/日志污染前面的断言。读它时注意每条
 * 测试先断言 HTTP 状态，再断言业务不变量（去重、限额、已看、兜底原因、rec_log 行）——这是写接口
 * 测试时值得模仿的结构。若只看一个测试类来学“系统怎么被验证”，就看这个。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "videorec.data-dir=src/test/resources/fixture",
        "spring.datasource.url=jdbc:h2:mem:videorec_api;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
})
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RecommendApiIntegrationTest {

    private static final List<Long> USER1_IDS = List.of(
            19L, 8L, 22L, 14L, 11L, 3L, 20L, 28L, 7L, 26L,
            16L, 24L, 13L, 9L, 17L, 25L, 6L, 10L, 27L, 12L);
    private static final List<Long> USER1_COUNT50_IDS = List.of(
            19L, 8L, 22L, 14L, 11L, 3L, 20L, 28L, 7L, 26L,
            16L, 24L, 13L, 9L, 17L, 25L, 6L, 10L, 27L, 12L,
            23L, 18L, 21L);
    private static final List<Long> FALLBACK_HOT_IDS = List.of(
            22L, 14L, 8L, 19L, 5L, 1L, 11L, 26L, 3L, 16L,
            28L, 7L, 13L, 2L, 24L, 9L, 17L, 20L, 6L, 25L);
    private static final List<Long> USER6_IDS = List.of(
            19L, 22L, 5L, 14L, 3L, 8L, 1L, 28L, 26L, 16L,
            24L, 7L, 20L, 13L, 9L, 17L, 6L, 10L, 27L, 23L);
    private static final List<Long> USER5_IDS = List.of(
            19L, 22L, 1L, 14L, 11L, 8L, 7L, 5L, 3L, 28L,
            26L, 16L, 24L, 20L, 13L, 9L, 17L, 6L, 10L, 27L);
    private static final List<Long> USER7_AFTER_REPORT_IDS = List.of(
            19L, 22L, 14L, 11L, 8L, 10L, 5L, 3L, 1L, 28L,
            26L, 16L, 24L, 7L, 20L, 13L, 9L, 17L, 6L, 27L);

    @LocalServerPort
    private int port;

    private HttpJson http;

    @BeforeEach
    void setUpHttp() {
        http = new HttpJson(port);
    }

    // ------------------------------------------------------------------ helpers

    private JsonNode getOk(String path) {
        HttpJson.Resp resp = http.get(path);
        assertThat(resp.status()).as("GET %s -> %s", path, resp.body()).isEqualTo(200);
        assertThat(resp.json()).as("JSON body of GET %s", path).isNotNull();
        return resp.json();
    }

    private static List<Long> ids(JsonNode items) {
        List<Long> out = new ArrayList<>();
        for (JsonNode item : items) {
            out.add(item.get("videoId").asLong());
        }
        return out;
    }

    private static List<String> texts(JsonNode array) {
        List<String> out = new ArrayList<>();
        for (JsonNode node : array) {
            out.add(node.asText());
        }
        return out;
    }

    private static List<Integer> numbers(JsonNode array) {
        List<Integer> out = new ArrayList<>();
        for (JsonNode node : array) {
            out.add(node.asInt());
        }
        return out;
    }

    private static void assertTrace(JsonNode trace, String channel, int quota, int candidates,
                                    int selected, String status, boolean timedOut) {
        assertThat(trace.path("channel").asText()).isEqualTo(channel);
        assertThat(trace.path("quota").asInt()).isEqualTo(quota);
        assertThat(trace.path("candidates").asInt()).isEqualTo(candidates);
        assertThat(trace.path("selected").asInt()).isEqualTo(selected);
        assertThat(trace.path("status").asText()).isEqualTo(status);
        assertThat(trace.path("timedOut").asBoolean()).isEqualTo(timedOut);
        assertThat(trace.path("elapsedMs").asDouble()).isGreaterThanOrEqualTo(0.0);
    }

    /** Jackson omits null values (non_null inclusion); an absent fallbackReason means "no fallback". */
    private static void assertNoFallbackReason(JsonNode node) {
        assertThat(node.hasNonNull("fallbackReason")).as("fallbackReason must be absent when not falling back").isFalse();
    }

    private void assertError(HttpJson.Resp resp, int status, String code) {
        assertThat(resp.status()).as(resp.body()).isEqualTo(status);
        assertThat(resp.code()).as(resp.body()).isEqualTo(code);
    }

    private void assertReportError(String json, int status, String code) {
        assertError(http.post("/api/v1/action/report", json), status, code);
    }

    /** The seeded hot fallback: all hot videos by score (used when nothing can be filtered). */
    private static void assertHotFallbackOrder(JsonNode items) {
        assertThat(ids(items)).containsExactlyElementsOf(FALLBACK_HOT_IDS);
    }

    // ------------------------------------------------------------------ tests

    @Test
    @Order(1)
    void healthReportsLoadedFixtureAndDemoClock() {
        JsonNode h = getOk("/api/v1/health");
        assertThat(h.path("status").asText()).isEqualTo("UP");
        assertThat(h.path("service").asText()).isEqualTo("videorec");
        assertThat(h.path("version").asText()).isEqualTo("0.1.0");
        assertThat(h.path("clockEpochSeconds").asLong()).isEqualTo(1800000000L);
        assertThat(h.path("clockIso").asText()).isEqualTo("2027-01-15T08:00:00Z");
        assertThat(h.path("videos").asInt()).isEqualTo(30);
        assertThat(h.path("users").asInt()).isEqualTo(7);
        assertThat(h.path("actions").asInt()).isEqualTo(40);
        assertThat(h.path("hotVideos").asInt()).isEqualTo(30);
        assertThat(h.path("similarityRows").asInt()).isEqualTo(110);
        assertThat(h.path("storage").asText()).isEqualTo("h2-mem");
    }

    @Test
    @Order(2)
    void user1DefaultRecommendationUsesAllChannelsAndCaps() {
        JsonNode r = getOk("/api/v1/recommend?userId=1");

        assertThat(r.path("userId").asLong()).isEqualTo(1L);
        assertThat(r.path("scene").asText()).isEqualTo("home");
        assertThat(r.path("device").asText()).isEqualTo("web");
        assertThat(r.path("requestedCount").asInt()).isEqualTo(20);
        assertThat(r.path("count").asInt()).isEqualTo(20);
        assertThat(r.path("fallback").asBoolean()).isFalse();
        assertNoFallbackReason(r);
        assertThat(r.path("requestId").asText()).startsWith("req_");
        assertThat(r.path("costMs").asDouble()).isGreaterThanOrEqualTo(0.0);

        JsonNode items = r.path("items");
        assertThat(items.size()).isEqualTo(20);
        assertThat(ids(items)).containsExactlyElementsOf(USER1_IDS);
        // user 1's 7-day watched set is {1,2,5}; video 8's play is older than 7 days (still a
        // positive interest seed) and video 10 is click-only, so neither is filtered.
        assertThat(ids(items)).doesNotContain(1L, 2L, 5L);
        assertThat(ids(items)).contains(8L);

        // Item 1 is the rank-1 hot video; all of its fields are pinned.
        JsonNode first = items.get(0);
        assertThat(first.path("position").asInt()).isEqualTo(1);
        assertThat(first.path("videoId").asLong()).isEqualTo(19L);
        assertThat(first.path("title").asText()).isEqualTo("样本影片19");
        assertThat(first.path("coverUrl").asText()).isEqualTo("/covers/19.svg");
        assertThat(first.path("duration").asInt()).isEqualTo(120);
        assertThat(first.path("score").asDouble()).isEqualTo(0.9112);
        assertThat(first.path("recallChannel").asText()).isEqualTo("hot");
        assertThat(texts(first.path("recallChannels"))).containsExactly("hot", "itemcf", "tag", "new");
        assertThat(first.path("reason").asText()).isEqualTo("近7天全站热门 · 第5名");
        assertThat(first.path("categoryId").asLong()).isEqualTo(1L);
        assertThat(first.path("categoryName").asText()).isEqualTo("动画");
        assertThat(first.path("authorId").asLong()).isEqualTo(107L);
        assertThat(first.path("authorName").asText()).isEqualTo("创作者107");

        // Every item: position sequence, non-increasing score, valid channel references, distinct ids.
        double previousScore = Double.MAX_VALUE;
        Map<Long, Integer> perCategory = new HashMap<>();
        Map<Long, Integer> perAuthor = new HashMap<>();
        java.util.Set<Long> seen = new java.util.HashSet<>();
        for (int i = 0; i < items.size(); i++) {
            JsonNode item = items.get(i);
            assertThat(item.path("position").asInt()).isEqualTo(i + 1);
            assertThat(seen.add(item.path("videoId").asLong())).as("duplicate video in response").isTrue();
            double score = item.path("score").asDouble();
            assertThat(score).as("scores must be non-increasing at position %s", i + 1)
                    .isLessThanOrEqualTo(previousScore + 1e-9);
            previousScore = score;

            String primary = item.path("recallChannel").asText();
            assertThat(List.of("hot", "itemcf", "tag", "new")).contains(primary);
            assertThat(texts(item.path("recallChannels"))).contains(primary);
            assertThat(item.path("reason").asText()).isNotBlank();
            assertThat(item.path("coverUrl").asText()).isEqualTo("/covers/" + item.path("videoId").asLong() + ".svg");
            perCategory.merge(item.path("categoryId").asLong(), 1, Integer::sum);
            perAuthor.merge(item.path("authorId").asLong(), 1, Integer::sum);
        }
        assertThat(perCategory.values()).allSatisfy(count -> assertThat(count).isLessThanOrEqualTo(4));
        assertThat(perAuthor.values()).allSatisfy(count -> assertThat(count).isLessThanOrEqualTo(2));

        JsonNode trace = r.path("channelTrace");
        assertThat(trace.size()).isEqualTo(4);
        assertTrace(trace.get(0), "hot", 60, 28, 28, "ok", false);
        assertTrace(trace.get(1), "itemcf", 80, 11, 11, "ok", false);
        assertTrace(trace.get(2), "tag", 40, 21, 21, "ok", false);
        assertTrace(trace.get(3), "new", 20, 8, 8, "ok", false);
        for (JsonNode t : trace) {
            assertThat(t.hasNonNull("error")).as("error must be omitted for a successful channel").isFalse();
        }
    }

    @Test
    @Order(3)
    void countIsHonouredCappedByPoolAndStableAcrossCalls() {
        JsonNode fifty = getOk("/api/v1/recommend?userId=1&count=50");
        assertThat(fifty.path("requestedCount").asInt()).isEqualTo(50);
        // Only 23 un-watched candidates exist in the fixture; the service returns what it has.
        assertThat(fifty.path("count").asInt()).isEqualTo(23);
        assertThat(fifty.path("items").size()).isEqualTo(23);
        assertThat(ids(fifty.path("items"))).containsExactlyElementsOf(USER1_COUNT50_IDS);

        JsonNode again = getOk("/api/v1/recommend?userId=1&count=50");
        assertThat(ids(again.path("items"))).containsExactlyElementsOf(USER1_COUNT50_IDS);
        assertThat(again.path("requestId").asText()).isNotEqualTo(fifty.path("requestId").asText());

        JsonNode one = getOk("/api/v1/recommend?userId=1&count=1");
        assertThat(one.path("requestedCount").asInt()).isEqualTo(1);
        assertThat(one.path("count").asInt()).isEqualTo(1);
        assertThat(ids(one.path("items"))).containsExactly(19L);

        JsonNode custom = getOk("/api/v1/recommend?userId=1&scene=related&device=ios&count=3");
        assertThat(custom.path("scene").asText()).isEqualTo("related");
        assertThat(custom.path("device").asText()).isEqualTo("ios");
        assertThat(custom.path("requestedCount").asInt()).isEqualTo(3);
        assertThat(custom.path("count").asInt()).isEqualTo(3);
        assertThat(ids(custom.path("items"))).containsExactly(19L, 8L, 22L);
    }

    @Test
    @Order(4)
    void user6BoundaryActionsAreClassifiedByTheSevenDayWindow() {
        // Video 11 was liked inside the window -> watched; 12 was played exactly at the cutoff
        // (1800000000 - 7*86400 = 1799395200) -> watched; 13's old play (1799395199) is outside -> kept.
        JsonNode r = getOk("/api/v1/recommend?userId=6");
        assertThat(r.path("fallback").asBoolean()).isFalse();
        assertThat(r.path("count").asInt()).isEqualTo(20);
        assertThat(ids(r.path("items"))).containsExactlyElementsOf(USER6_IDS);
        assertThat(ids(r.path("items"))).doesNotContain(11L, 12L);
        assertThat(ids(r.path("items"))).contains(13L);

        JsonNode trace = r.path("channelTrace");
        assertThat(trace.size()).isEqualTo(4);
        assertThat(trace.get(1).path("candidates").asInt()).isEqualTo(3);
        assertThat(trace.get(2).path("candidates").asInt()).isEqualTo(9);
        assertThat(trace.get(3).path("candidates").asInt()).isEqualTo(8);
    }

    @Test
    @Order(5)
    void oldPositiveActionsStillCountAsHistoryButNotAsRecentWatched() {
        // user 5's likes on videos 1 and 3 are older than 7 days: they seed recall and reappear.
        JsonNode r = getOk("/api/v1/recommend?userId=5");
        assertThat(r.path("fallback").asBoolean()).isFalse();
        assertThat(r.path("count").asInt()).isEqualTo(20);
        assertThat(ids(r.path("items"))).containsExactlyElementsOf(USER5_IDS);
        assertThat(ids(r.path("items"))).contains(1L, 3L);
        assertThat(r.path("channelTrace").get(1).path("candidates").asInt()).isEqualTo(4);
    }

    @Test
    @Order(6)
    void userWhoWatchedEverythingGetsRelaxedHotFallback() {
        JsonNode r = getOk("/api/v1/recommend?userId=4");
        assertThat(r.path("fallback").asBoolean()).isTrue();
        assertThat(r.path("fallbackReason").asText()).isEqualTo("filtered_empty");
        assertThat(r.path("count").asInt()).isEqualTo(20);
        assertThat(r.path("items").size()).isEqualTo(20);
        assertHotFallbackOrder(r.path("items"));

        JsonNode first = r.path("items").get(0);
        assertThat(first.path("position").asInt()).isEqualTo(1);
        assertThat(first.path("videoId").asLong()).isEqualTo(22L);
        assertThat(first.path("score").asDouble()).isEqualTo(1.0);
        assertThat(first.path("recallChannel").asText()).isEqualTo("fallback_hot");
        assertThat(texts(first.path("recallChannels"))).containsExactly("fallback_hot");
        assertThat(first.path("reason").asText()).isEqualTo("热门兜底 · 已看放宽 · 第1名");

        // Recall ran fine; the emptiness came from filtering, so the real channel trace is kept.
        JsonNode trace = r.path("channelTrace");
        assertThat(trace.size()).isEqualTo(4);
        assertThat(trace.get(0).path("status").asText()).isEqualTo("ok");
        assertThat(trace.get(0).path("candidates").asInt()).isEqualTo(28);
        assertThat(trace.get(1).path("candidates").asInt()).isEqualTo(4);
        assertThat(trace.get(2).path("candidates").asInt()).isEqualTo(10);
        assertThat(trace.get(3).path("candidates").asInt()).isEqualTo(8);
    }

    @Test
    @Order(7)
    void usersWithNoPositiveHistoryUseHotFallbackWithoutCallingRecall() {
        for (String path : List.of("/api/v1/recommend?userId=3", "/api/v1/recommend?userId=2")) {
            JsonNode r = getOk(path);
            assertThat(r.path("fallback").asBoolean()).as(path).isTrue();
            assertThat(r.path("fallbackReason").asText()).as(path).isEqualTo("no_history");
            assertThat(r.path("count").asInt()).as(path).isEqualTo(20);
            assertThat(ids(r.path("items"))).as(path).containsExactlyElementsOf(FALLBACK_HOT_IDS);
            assertThat(r.path("channelTrace").size()).as(path).isEqualTo(0);
            for (JsonNode item : r.path("items")) {
                assertThat(item.path("recallChannel").asText()).isEqualTo("fallback_hot");
                assertThat(texts(item.path("recallChannels"))).containsExactly("fallback_hot");
                assertThat(item.path("reason").asText()).startsWith("热门兜底");
            }
        }
    }

    @Test
    @Order(8)
    void unknownUserUsesMissingUserFallback() {
        JsonNode r = getOk("/api/v1/recommend?userId=999999");
        assertThat(r.path("fallback").asBoolean()).isTrue();
        assertThat(r.path("fallbackReason").asText()).isEqualTo("missing_user");
        assertThat(r.path("count").asInt()).isEqualTo(20);
        assertHotFallbackOrder(r.path("items"));
        assertThat(r.path("channelTrace").size()).isEqualTo(0);
        assertThat(r.path("items").get(0).path("reason").asText()).isEqualTo("热门兜底 · 第1名");
        assertThat(r.path("items").get(0).path("recallChannel").asText()).isEqualTo("fallback_hot");
    }

    @Test
    @Order(9)
    void invalidRecommendRequestsAreRejectedWithStableCodes() {
        assertError(http.get("/api/v1/recommend"), 400, "BAD_REQUEST");
        assertError(http.get("/api/v1/recommend?userId=abc"), 400, "BAD_REQUEST");
        assertError(http.get("/api/v1/recommend?userId=0"), 400, "INVALID_USER_ID");
        assertError(http.get("/api/v1/recommend?userId=-5"), 400, "INVALID_USER_ID");
        assertError(http.get("/api/v1/recommend?userId=1&count=0"), 400, "INVALID_COUNT");
        assertError(http.get("/api/v1/recommend?userId=1&count=51"), 400, "INVALID_COUNT");
        assertError(http.get("/api/v1/recommend?userId=1&count=abc"), 400, "BAD_REQUEST");
        assertError(http.get("/api/v1/recommend?userId=1&scene=unknown"), 400, "INVALID_SCENE");
        assertError(http.get("/api/v1/recommend?userId=1&device=windows"), 400, "INVALID_DEVICE");

        JsonNode defaults = getOk("/api/v1/recommend?userId=1&scene=&device=");
        assertThat(defaults.path("scene").asText()).isEqualTo("home");
        assertThat(defaults.path("device").asText()).isEqualTo("web");
    }

    @Test
    @Order(10)
    void invalidActionReportsAreRejectedBeforeAnyInsert() {
        assertReportError("{}", 400, "INVALID_USER_ID");
        assertReportError("{\"userId\":0,\"videoId\":1,\"actionType\":2}", 400, "INVALID_USER_ID");
        assertReportError("{\"userId\":1,\"videoId\":0,\"actionType\":2}", 400, "INVALID_VIDEO_ID");
        assertReportError("{\"userId\":1,\"videoId\":1}", 400, "INVALID_ACTION_TYPE");
        assertReportError("{\"userId\":1,\"videoId\":1,\"actionType\":0}", 400, "INVALID_ACTION_TYPE");
        assertReportError("{\"userId\":1,\"videoId\":1,\"actionType\":8}", 400, "INVALID_ACTION_TYPE");
        assertReportError("{\"userId\":1,\"videoId\":1,\"actionType\":2,\"rating\":0}", 400, "INVALID_RATING");
        assertReportError("{\"userId\":1,\"videoId\":1,\"actionType\":2,\"rating\":6}", 400, "INVALID_RATING");
        assertReportError("{\"userId\":1,\"videoId\":1,\"actionType\":2,\"playDurationSec\":-1}",
                400, "INVALID_PLAY_DURATION");
        assertReportError("{\"userId\":1,\"videoId\":1,\"actionType\":2,\"scene\":\"bogus\"}", 400, "INVALID_SCENE");
        assertReportError("{\"userId\":1,\"videoId\":1,\"actionType\":2,\"device\":\"bogus\"}", 400, "INVALID_DEVICE");
        String longRequestId = "r".repeat(65);
        assertReportError("{\"userId\":1,\"videoId\":1,\"actionType\":2,\"requestId\":\"" + longRequestId + "\"}",
                400, "INVALID_REQUEST_ID");
        assertReportError("{\"userId\":999999,\"videoId\":1,\"actionType\":2}", 404, "USER_NOT_FOUND");
        assertReportError("{\"userId\":1,\"videoId\":999999,\"actionType\":2}", 404, "VIDEO_NOT_FOUND");
        assertReportError("{", 400, "BAD_REQUEST");

        // Missing body (no Content-Type) used to become a 500; it must be a client error.
        assertError(http.postWithoutBody("/api/v1/action/report"), 400, "BAD_REQUEST");
        // A JSON literal null body is indistinguishable from an absent body at the controller.
        assertReportError("null", 400, "BAD_REQUEST");
    }

    @Test
    @Order(11)
    void actionStateReturnsSeededStableStatesForRequestedUser() {
        // User 7 only has a click (type 2); unlike/favorite/finish are the only recoverable states.
        JsonNode user7 = getOk("/api/v1/action/state?userId=7");
        assertThat(user7.path("userId").asLong()).isEqualTo(7L);
        assertThat(user7.path("count").asInt()).isZero();
        assertThat(user7.path("items").size()).isZero();

        // User 1 has finish(4), like(5), finish(4) on videos 5, 2, 1 (newest first by event time);
        // their old click (video 10) and play (video 8) must not be returned as stable state.
        JsonNode user1 = getOk("/api/v1/action/state?userId=1");
        assertThat(user1.path("userId").asLong()).isEqualTo(1L);
        assertThat(user1.path("count").asInt()).isEqualTo(3);
        assertThat(ids(user1.path("items"))).containsExactly(1L, 2L, 5L);
        JsonNode first = user1.path("items").get(0);
        assertThat(first.path("videoId").asLong()).isEqualTo(1L);
        assertThat(first.path("title").asText()).isEqualTo("样本影片01");
        assertThat(first.path("coverUrl").asText()).isEqualTo("/covers/1.svg");
        assertThat(first.path("duration").asInt()).isEqualTo(75);
        assertThat(first.path("categoryName").asText()).isEqualTo("动画");
        assertThat(first.path("authorName").asText()).isEqualTo("创作者101");
        assertThat(numbers(first.path("actionTypes"))).containsExactly(4);
        assertThat(first.path("lastActionTime").asLong()).isEqualTo(1799913600L);
        assertThat(numbers(user1.path("items").get(1).path("actionTypes"))).containsExactly(5);
        assertThat(numbers(user1.path("items").get(2).path("actionTypes"))).containsExactly(4);

        // Another user's many play actions (type 3) are excluded; only the finish state remains.
        JsonNode user4 = getOk("/api/v1/action/state?userId=4");
        assertThat(ids(user4.path("items"))).containsExactly(1L);
        assertThat(numbers(user4.path("items").get(0).path("actionTypes"))).containsExactly(4);

        JsonNode user6 = getOk("/api/v1/action/state?userId=6");
        assertThat(ids(user6.path("items"))).containsExactly(11L);
        assertThat(numbers(user6.path("items").get(0).path("actionTypes"))).containsExactly(5);

        assertError(http.get("/api/v1/action/state"), 400, "BAD_REQUEST");
        assertError(http.get("/api/v1/action/state?userId=0"), 400, "INVALID_USER_ID");
        assertError(http.get("/api/v1/action/state?userId=-1"), 400, "INVALID_USER_ID");
        assertError(http.get("/api/v1/action/state?userId=abc"), 400, "BAD_REQUEST");
        assertError(http.get("/api/v1/action/state?userId=999999"), 404, "USER_NOT_FOUND");
        assertError(http.post("/api/v1/action/state?userId=1", "{}"), 405, "METHOD_NOT_ALLOWED");
    }

    @Test
    @Order(12)
    void reportPersistsAndChangesNextRecommendationAndLogs() {
        // ---- before: user 7 only clicked (type 2); no positive history -> hot fallback.
        JsonNode before = getOk("/api/v1/recommend?userId=7");
        assertThat(before.path("fallback").asBoolean()).isTrue();
        assertThat(before.path("fallbackReason").asText()).isEqualTo("no_history");
        assertThat(before.path("channelTrace").size()).isEqualTo(0);
        assertThat(ids(before.path("items"))).containsExactlyElementsOf(FALLBACK_HOT_IDS);
        String beforeRequestId = before.path("requestId").asText();

        JsonNode logsBefore = getOk("/api/v1/rec/logs?userId=7&limit=10");
        assertThat(logsBefore.path("count").asInt()).isEqualTo(1);
        JsonNode logBefore = logsBefore.path("logs").get(0);
        assertThat(logBefore.path("requestId").asText()).isEqualTo(beforeRequestId);
        assertThat(logBefore.path("userId").asLong()).isEqualTo(7L);
        assertThat(logBefore.path("scene").asText()).isEqualTo("home");
        assertThat(logBefore.path("device").asText()).isEqualTo("web");
        assertThat(logBefore.path("itemCount").asInt()).isEqualTo(20);
        assertThat(logBefore.path("fallback").asBoolean()).isTrue();
        assertThat(logBefore.path("fallbackReason").asText()).isEqualTo("no_history");
        assertThat(logBefore.path("costMs").asDouble()).isGreaterThanOrEqualTo(0.0);
        assertThat(logBefore.path("createTime").asLong()).isEqualTo(1800000000L);

        // ---- report a like for video 4 (type 5), attached to the prior requestId.
        String reportBody = "{\"userId\":7,\"videoId\":4,\"actionType\":5,\"rating\":5,"
                + "\"playDurationSec\":120,\"scene\":\"home\",\"device\":\"web\","
                + "\"requestId\":\"" + beforeRequestId + "\"}";
        HttpJson.Resp reportResp = http.post("/api/v1/action/report", reportBody);
        assertThat(reportResp.status()).as(reportResp.body()).isEqualTo(200);
        JsonNode report = reportResp.json();
        assertThat(report.path("accepted").asBoolean()).isTrue();
        assertThat(report.path("actionId").asLong()).isPositive();
        assertThat(report.path("userId").asLong()).isEqualTo(7L);
        assertThat(report.path("videoId").asLong()).isEqualTo(4L);
        assertThat(report.path("actionType").asInt()).isEqualTo(5);
        assertThat(report.path("requestId").asText()).isEqualTo(beforeRequestId);
        assertThat(report.path("createTime").asLong()).isEqualTo(1800000000L);

        // The new like is immediately readable for this user only; metadata comes from the catalog.
        JsonNode stateAfterLike = getOk("/api/v1/action/state?userId=7");
        assertThat(stateAfterLike.path("count").asInt()).isEqualTo(1);
        JsonNode liked = stateAfterLike.path("items").get(0);
        assertThat(liked.path("videoId").asLong()).isEqualTo(4L);
        assertThat(liked.path("title").asText()).isEqualTo("样本影片04");
        assertThat(liked.path("coverUrl").asText()).isEqualTo("/covers/4.svg");
        assertThat(liked.path("duration").asInt()).isEqualTo(120);
        assertThat(liked.path("categoryName").asText()).isEqualTo("悬疑");
        assertThat(liked.path("authorName").asText()).isEqualTo("创作者104");
        assertThat(numbers(liked.path("actionTypes"))).containsExactly(5);
        assertThat(liked.path("lastActionTime").asLong()).isEqualTo(1800000000L);

        // ---- after: the like seeds recall; video 4 is now watched and must not be recommended.
        JsonNode after = getOk("/api/v1/recommend?userId=7");
        assertThat(after.path("fallback").asBoolean()).isFalse();
        assertNoFallbackReason(after);
        assertThat(after.path("count").asInt()).isEqualTo(20);
        assertThat(ids(after.path("items"))).containsExactlyElementsOf(USER7_AFTER_REPORT_IDS);
        assertThat(ids(after.path("items"))).doesNotContain(4L);
        String afterRequestId = after.path("requestId").asText();
        assertThat(afterRequestId).isNotEqualTo(beforeRequestId);

        JsonNode trace = after.path("channelTrace");
        assertThat(trace.size()).isEqualTo(4);
        assertThat(trace.get(0).path("candidates").asInt()).isEqualTo(28);
        assertThat(trace.get(1).path("candidates").asInt()).isEqualTo(4);
        assertThat(trace.get(2).path("candidates").asInt()).isEqualTo(9);
        assertThat(trace.get(3).path("candidates").asInt()).isEqualTo(8);
        for (JsonNode t : trace) {
            assertThat(t.path("status").asText()).isEqualTo("ok");
        }

        // ---- logs for user 7 now contain both requests, newest (after) first.
        JsonNode logsAfter = getOk("/api/v1/rec/logs?userId=7&limit=10");
        assertThat(logsAfter.path("count").asInt()).isEqualTo(2);
        assertThat(logsAfter.path("logs").size()).isEqualTo(2);
        JsonNode logsArray = logsAfter.path("logs");
        Map<String, JsonNode> byRequestId = new LinkedHashMap<>();
        for (JsonNode log : logsArray) {
            byRequestId.put(log.path("requestId").asText(), log);
        }
        assertThat(byRequestId.keySet()).containsExactlyInAnyOrder(beforeRequestId, afterRequestId);
        JsonNode afterLog = byRequestId.get(afterRequestId);
        assertThat(afterLog.path("itemCount").asInt()).isEqualTo(20);
        assertThat(afterLog.path("fallback").asBoolean()).isFalse();
        assertNoFallbackReason(afterLog);
        assertThat(afterLog.path("costMs").asDouble()).isGreaterThanOrEqualTo(0.0);
        assertThat(afterLog.path("createTime").asLong()).isEqualTo(1800000000L);
        // Both rows share create_time, so the repository's tie-break is request_id DESC.
        assertThat(logsArray.get(0).path("requestId").asText())
                .isGreaterThan(logsArray.get(1).path("requestId").asText());

        // More reports on the same video merge into one item; duplicate likes collapse and a
        // click (type 2) stays out of the recoverable state.
        for (int actionType : new int[]{5, 6, 4, 2}) {
            String extraBody = "{\"userId\":7,\"videoId\":4,\"actionType\":" + actionType + "}";
            HttpJson.Resp extra = http.post("/api/v1/action/report", extraBody);
            assertThat(extra.status()).as(extra.body()).isEqualTo(200);
            assertThat(extra.json().path("accepted").asBoolean()).isTrue();
        }
        JsonNode merged = getOk("/api/v1/action/state?userId=7");
        assertThat(merged.path("count").asInt()).isEqualTo(1);
        assertThat(merged.path("items").size()).isEqualTo(1);
        assertThat(merged.path("items").get(0).path("videoId").asLong()).isEqualTo(4L);
        assertThat(numbers(merged.path("items").get(0).path("actionTypes"))).containsExactly(4, 5, 6);
        assertThat(merged.path("items").get(0).path("lastActionTime").asLong()).isEqualTo(1800000000L);
    }

    @Test
    @Order(13)
    void recLogsEndpointChecksLimitsOrderAndFilters() {
        JsonNode all = getOk("/api/v1/rec/logs?limit=100");
        assertThat(all.path("count").asInt()).isEqualTo(all.path("logs").size());
        assertThat(all.path("count").asInt()).isGreaterThanOrEqualTo(10);

        // Newest first: create_time DESC, request_id DESC on ties (all fixture-clock rows tie).
        JsonNode logs = all.path("logs");
        for (int i = 1; i < logs.size(); i++) {
            long prevTime = logs.get(i - 1).path("createTime").asLong();
            long time = logs.get(i).path("createTime").asLong();
            assertThat(prevTime).isGreaterThanOrEqualTo(time);
            if (prevTime == time) {
                assertThat(logs.get(i - 1).path("requestId").asText())
                        .isGreaterThan(logs.get(i).path("requestId").asText());
            }
        }

        JsonNode limited = getOk("/api/v1/rec/logs?limit=3");
        assertThat(limited.path("count").asInt()).isEqualTo(3);
        assertThat(limited.path("logs").size()).isEqualTo(3);
        assertThat(limited.path("logs").get(0).path("requestId").asText())
                .isEqualTo(logs.get(0).path("requestId").asText());

        JsonNode userFiltered = getOk("/api/v1/rec/logs?userId=7&limit=100");
        assertThat(userFiltered.path("count").asInt()).isEqualTo(2);
        for (JsonNode log : userFiltered.path("logs")) {
            assertThat(log.path("userId").asLong()).isEqualTo(7L);
        }

        JsonNode single = getOk("/api/v1/rec/logs?userId=7&limit=1");
        assertThat(single.path("count").asInt()).isEqualTo(1);
        assertThat(single.path("logs").size()).isEqualTo(1);

        assertError(http.get("/api/v1/rec/logs?limit=0"), 400, "INVALID_LIMIT");
        assertError(http.get("/api/v1/rec/logs?limit=101"), 400, "INVALID_LIMIT");
        assertError(http.get("/api/v1/rec/logs?limit=abc"), 400, "BAD_REQUEST");
        assertError(http.get("/api/v1/rec/logs?userId=0"), 400, "INVALID_USER_ID");
        assertError(http.get("/api/v1/rec/logs?userId=abc"), 400, "BAD_REQUEST");
    }

    @Test
    @Order(14)
    void coverEndpointServesDeterministicSvgAndRejectsUnknownFiles() {
        HttpJson.Resp cover = http.get("/covers/19.svg");
        assertThat(cover.status()).isEqualTo(200);
        assertThat(cover.header("Content-Type")).startsWith("image/svg+xml");
        assertThat(cover.header("Cache-Control")).contains("max-age=3600");
        assertThat(cover.body()).startsWith("<svg xmlns=\"http://www.w3.org/2000/svg\"");
        assertThat(cover.body()).contains("VideoRec ·", "样本影片19", "# 19 · 120s");

        assertError(http.get("/covers/999.svg"), 404, "COVER_NOT_FOUND");
        assertError(http.get("/covers/abc"), 404, "COVER_NOT_FOUND");
        assertError(http.get("/covers/1.png"), 404, "COVER_NOT_FOUND");
        assertError(http.get("/covers/1.SVG"), 404, "COVER_NOT_FOUND");
    }

    @Test
    @Order(15)
    void unknownRoutesAndWrongMethodsUseStableErrors() {
        assertError(http.get("/api/v1/does-not-exist"), 404, "NOT_FOUND");
        assertError(http.post("/api/v1/recommend?userId=1", "{}"), 405, "METHOD_NOT_ALLOWED");
        assertError(http.get("/api/v1/action/report"), 405, "METHOD_NOT_ALLOWED");
    }
}
