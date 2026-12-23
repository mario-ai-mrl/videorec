package com.videorec.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.videorec.recall.QuotaFuser;
import com.videorec.recall.RecallOrchestrator;
import com.videorec.recall.RecallRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Failure-path API tests. The recall orchestrator is replaced by a Mockito mock so that timeout,
 * channel-error, total-recall-failure and partial-result outcomes can be injected deterministically
 * while the real ranking, reranking, fallback, H2 logging and HTTP layers still run.
 *
 * <p><b>中文学习说明：</b>这是“失败路径”的集成测试。它只把 {@link RecallOrchestrator} 换成
 * Mockito mock，用 {@code when(...).thenReturn/thenThrow(...)} 注入各种结局：整体超时 →
 * {@code overall_timeout}（空 fused，但保留超时 trace）；所有通道异常 → {@code recall_error}；
 * 编排器本身抛异常 → {@code internal_error}；部分通道降级但仍有可用候选 → 正常返回并保留 trace；
 * 候选全部被过滤 → {@code filtered_empty}；未知用户/无正反馈 → 在召回前短路（验证 never 调用）。
 * 兜底时 API 仍是 200 且 {@code fallback=true}，并照常写 rec_log。排序/重排/兜底/H2/HTTP 都是真的。
 * 读它时可以注意如何用 Mockito 精确控制时间语义、如何断言“失败时返回的是 200 + 可解释原因”。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "videorec.data-dir=src/test/resources/fixture",
        "spring.datasource.url=jdbc:h2:mem:videorec_fallback;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
})
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class TimeoutFallbackIntegrationTest {

    @LocalServerPort
    private int port;

    @MockBean
    private RecallOrchestrator orchestrator;

    @Autowired
    private JdbcTemplate jdbc;

    private final ObjectMapper mapper = new ObjectMapper();
    private HttpJson http;

    @BeforeEach
    void setUp() {
        http = new HttpJson(port);
    }

    // ------------------------------------------------------------------ helpers

    private JsonNode getRecommend(String path) {
        HttpJson.Resp resp = http.get(path);
        assertThat(resp.status()).as("GET %s -> %s", path, resp.body()).isEqualTo(200);
        return resp.json();
    }

    private static LinkedHashMap<String, Integer> quotas() {
        LinkedHashMap<String, Integer> quotas = new LinkedHashMap<>();
        quotas.put("hot", 60);
        quotas.put("itemcf", 80);
        quotas.put("tag", 40);
        quotas.put("new", 20);
        return quotas;
    }

    private static RecallOrchestrator.Trace trace(String channel, int quota, int candidates, int selected,
                                                  double elapsedMs, String status, boolean timedOut, String error) {
        return new RecallOrchestrator.Trace(channel, quota, candidates, selected, elapsedMs, status, timedOut, error);
    }

    private static List<Long> ids(JsonNode items) {
        List<Long> out = new ArrayList<>();
        for (JsonNode item : items) {
            out.add(item.path("videoId").asLong());
        }
        return out;
    }

    private void assertHotFallbackItems(JsonNode items, int expectedSize) {
        assertThat(items.size()).isEqualTo(expectedSize);
        for (int i = 0; i < items.size(); i++) {
            JsonNode item = items.get(i);
            assertThat(item.path("position").asInt()).isEqualTo(i + 1);
            assertThat(item.path("recallChannel").asText()).isEqualTo("fallback_hot");
            assertThat(item.path("reason").asText()).startsWith("热门兜底");
            assertThat(item.path("score").asDouble()).isBetween(0.0, 1.0);
        }
    }

    private void assertRecLog(String requestId, boolean fallback, String fallbackReason) {
        assertThat(jdbc.queryForObject("SELECT fallback FROM rec_log WHERE request_id = ?", Boolean.class, requestId))
                .isEqualTo(fallback);
        assertThat(jdbc.queryForObject("SELECT fallback_reason FROM rec_log WHERE request_id = ?", String.class, requestId))
                .isEqualTo(fallbackReason);
    }

    /** Jackson omits null values (non_null inclusion); an absent fallbackReason means "no fallback". */
    private static void assertNoFallbackReason(JsonNode node) {
        assertThat(node.hasNonNull("fallbackReason")).as("fallbackReason must be absent when not falling back").isFalse();
    }

    // ------------------------------------------------------------------ tests

    @Test
    @Order(1)
    void overallTimeoutReturnsHotFallbackAndKeepsTimedOutTraces() {
        when(orchestrator.recall(any(RecallRequest.class), anyLong())).thenReturn(new RecallOrchestrator.Outcome(
                List.of(),
                quotas(),
                List.of(trace("hot", 60, 0, 0, 120.0, "timeout", true, "channel budget exhausted"),
                        trace("itemcf", 80, 0, 0, 120.0, "timeout", true, "channel budget exhausted")),
                true));

        // user 1 has a positive history, so recall is attempted; the deadline expires.
        JsonNode r = getRecommend("/api/v1/recommend?userId=1");
        assertThat(r.path("fallback").asBoolean()).isTrue();
        assertThat(r.path("fallbackReason").asText()).isEqualTo("overall_timeout");
        assertThat(r.path("requestedCount").asInt()).isEqualTo(20);
        assertThat(r.path("count").asInt()).isEqualTo(20);
        assertHotFallbackItems(r.path("items"), 20);
        // user 1's 7-day watched set is {1,2,5}; video 8's play is older than 7 days, so it may appear.
        assertThat(ids(r.path("items"))).doesNotContain(1L, 2L, 5L);
        assertThat(ids(r.path("items"))).contains(8L);

        JsonNode trace = r.path("channelTrace");
        assertThat(trace.size()).isEqualTo(2);
        assertThat(trace.get(0).path("channel").asText()).isEqualTo("hot");
        assertThat(trace.get(0).path("status").asText()).isEqualTo("timeout");
        assertThat(trace.get(0).path("timedOut").asBoolean()).isTrue();
        assertThat(trace.get(0).path("error").asText()).isNotBlank();
        assertThat(trace.get(1).path("channel").asText()).isEqualTo("itemcf");
        assertThat(trace.get(1).path("timedOut").asBoolean()).isTrue();

        String requestId = r.path("requestId").asText();
        assertRecLog(requestId, true, "overall_timeout");
        String traceJson = jdbc.queryForObject("SELECT channel_trace FROM rec_log WHERE request_id = ?", String.class, requestId);
        assertThat(traceJson).contains("\"status\":\"timeout\"", "\"timedOut\":true");
    }

    @Test
    @Order(2)
    void allChannelsErroredReturnsRecallErrorFallback() {
        when(orchestrator.recall(any(RecallRequest.class), anyLong())).thenReturn(new RecallOrchestrator.Outcome(
                List.of(),
                quotas(),
                List.of(trace("hot", 60, 0, 0, 3.5, "error", false, "hot boom"),
                        trace("itemcf", 80, 0, 0, 4.5, "error", false, "itemcf boom")),
                false));

        JsonNode r = getRecommend("/api/v1/recommend?userId=1");
        assertThat(r.path("fallback").asBoolean()).isTrue();
        assertThat(r.path("fallbackReason").asText()).isEqualTo("recall_error");
        assertThat(r.path("count").asInt()).isEqualTo(20);
        assertHotFallbackItems(r.path("items"), 20);

        JsonNode trace = r.path("channelTrace");
        assertThat(trace.size()).isEqualTo(2);
        assertThat(trace.get(0).path("status").asText()).isEqualTo("error");
        assertThat(trace.get(0).path("error").asText()).isEqualTo("hot boom");
        assertThat(trace.get(0).path("timedOut").asBoolean()).isFalse();
        assertThat(trace.get(1).path("error").asText()).isEqualTo("itemcf boom");

        assertRecLog(r.path("requestId").asText(), true, "recall_error");
    }

    @Test
    @Order(3)
    void unexpectedRecallExceptionReturnsInternalErrorFallback() {
        when(orchestrator.recall(any(RecallRequest.class), anyLong()))
                .thenThrow(new IllegalStateException("recall exploded"));

        JsonNode r = getRecommend("/api/v1/recommend?userId=1");
        assertThat(r.path("fallback").asBoolean()).isTrue();
        assertThat(r.path("fallbackReason").asText()).isEqualTo("internal_error");
        assertThat(r.path("count").asInt()).isEqualTo(20);
        assertThat(r.path("channelTrace").size()).isEqualTo(0);
        assertHotFallbackItems(r.path("items"), 20);
        assertThat(ids(r.path("items"))).doesNotContain(1L, 2L, 5L);
        assertThat(ids(r.path("items"))).contains(8L);

        assertRecLog(r.path("requestId").asText(), true, "internal_error");
    }

    @Test
    @Order(4)
    void partialDegradedRecallKeepsItsItemsAndTrace() throws Exception {
        List<QuotaFuser.FusedCandidate> fused = List.of(
                new QuotaFuser.FusedCandidate(19L, 0.9, "hot", List.of("hot"), "近7天全站热门 · 第5名"),
                new QuotaFuser.FusedCandidate(22L, 0.8, "tag", List.of("tag"), "匹配你的偏好标签：悬疑"));
        when(orchestrator.recall(any(RecallRequest.class), anyLong())).thenReturn(new RecallOrchestrator.Outcome(
                fused,
                quotas(),
                List.of(trace("hot", 60, 2, 2, 5.0, "ok", false, null),
                        trace("itemcf", 80, 0, 0, 120.0, "timeout", true, "channel budget exhausted")),
                false));

        JsonNode r = getRecommend("/api/v1/recommend?userId=1");
        assertThat(r.path("fallback").asBoolean()).isFalse();
        assertNoFallbackReason(r);
        assertThat(r.path("requestedCount").asInt()).isEqualTo(20);
        // Only the two fused candidates survive; the service reports what it has rather than padding.
        assertThat(r.path("count").asInt()).isEqualTo(2);
        assertThat(ids(r.path("items"))).containsExactlyInAnyOrder(19L, 22L);
        assertThat(r.path("items").get(0).path("position").asInt()).isEqualTo(1);
        assertThat(r.path("items").get(1).path("position").asInt()).isEqualTo(2);

        JsonNode trace = r.path("channelTrace");
        assertThat(trace.size()).isEqualTo(2);
        assertThat(trace.get(0).path("channel").asText()).isEqualTo("hot");
        assertThat(trace.get(0).path("status").asText()).isEqualTo("ok");
        assertThat(trace.get(1).path("channel").asText()).isEqualTo("itemcf");
        assertThat(trace.get(1).path("timedOut").asBoolean()).isTrue();

        String requestId = r.path("requestId").asText();
        assertRecLog(requestId, false, null);
        String itemsJson = jdbc.queryForObject("SELECT items FROM rec_log WHERE request_id = ?", String.class, requestId);
        assertThat(mapper.readTree(itemsJson).size()).isEqualTo(2);
    }

    @Test
    @Order(5)
    void successfulRecallWithNoUsableCandidatesIsFilteredEmpty() {
        when(orchestrator.recall(any(RecallRequest.class), anyLong())).thenReturn(new RecallOrchestrator.Outcome(
                List.of(),
                quotas(),
                List.of(trace("hot", 60, 0, 0, 1.0, "ok", false, null),
                        trace("new", 20, 0, 0, 1.0, "ok", false, null)),
                false));

        JsonNode r = getRecommend("/api/v1/recommend?userId=1");
        assertThat(r.path("fallback").asBoolean()).isTrue();
        assertThat(r.path("fallbackReason").asText()).isEqualTo("filtered_empty");
        assertThat(r.path("count").asInt()).isEqualTo(20);
        assertHotFallbackItems(r.path("items"), 20);
        assertThat(r.path("channelTrace").size()).isEqualTo(2);
        assertThat(r.path("channelTrace").get(0).path("status").asText()).isEqualTo("ok");

        assertRecLog(r.path("requestId").asText(), true, "filtered_empty");
    }

    @Test
    @Order(6)
    void missingUserOrNoPositiveHistoryShortCircuitsRecallEntirely() {
        JsonNode missing = getRecommend("/api/v1/recommend?userId=999999");
        assertThat(missing.path("fallbackReason").asText()).isEqualTo("missing_user");
        assertThat(missing.path("count").asInt()).isEqualTo(20);

        JsonNode noHistory = getRecommend("/api/v1/recommend?userId=2");
        assertThat(noHistory.path("fallbackReason").asText()).isEqualTo("no_history");
        assertThat(noHistory.path("count").asInt()).isEqualTo(20);

        verify(orchestrator, never()).recall(any(RecallRequest.class), anyLong());
    }
}
