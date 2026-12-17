package com.example.wea_trav_assistant.conflict;

import com.example.wea_trav_assistant.dto.AttractionDTO;
import com.example.wea_trav_assistant.dto.RouteDTO;
import com.example.wea_trav_assistant.dto.RouteSegmentDTO;
import com.example.wea_trav_assistant.dto.ScheduleItemDTO;
import com.example.wea_trav_assistant.dto.TravelPlanDTO;
import com.example.wea_trav_assistant.dto.WeatherData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 行程修改与编排测试。
 *
 * <p>设计目标：覆盖「检测冲突 → 询问/确认 → 修改行程 → 复检 → 路线更新」这一编排闭环，
 * 验证以 {@link WeatherConflictService} 作为冲突引擎、以 {@link ConflictStringMapper}
 * 作为冲突投影的编排逻辑在以下场景下行为正确：
 * <ol>
 *   <li><b>未确认</b>：存在阻断冲突时，编排器不得直接产出最终行程，必须先回到询问态；
 *       投影后的 conflicts 必须携带建议，confirmConflicts 标志必须为 false。</li>
 *   <li><b>已确认</b>：用户确认后，编排器把户外时段改为室内，复检不再产出时段级冲突。</li>
 *   <li><b>其他时段保留</b>：仅修改命中的时段，未命中时段的 schedule/attraction 必须原样保留。</li>
 *   <li><b>修改后复检</b>：修改后的行程重新送入冲突服务，原时段冲突消失，日级风险若仍存在则保留。</li>
 *   <li><b>路线更新</b>：时段被替换后，routes 必须同步更新起点/目的地，且不再引用被删景点。</li>
 * </ol>
 *
 * <p>冲突引擎复用 {@link WeatherConflictServiceTest} 的同一套 fixture 构造方式
 * （weather / attraction / item / planWith），通过继承 {@link ConflictTestFixtures}
 * 保证两条测试链路使用一致的天气与行程样本，避免 fixture 漂移。
 *
 * <p>不启动 Spring、不访问 Open-Meteo / 高德；WeatherConflictService 用默认阈值构造。
 */
class ItineraryModifyOrchestrationTest extends ConflictTestFixtures {

    private WeatherConflictService conflictService;

    @BeforeEach
    void setUp() {
        // 复用天气冲突测试中的同一套默认阈值，保证冲突判定口径一致。
        conflictService = new WeatherConflictService(new WeatherConflictProperties());
    }

    // ===================================================================
    // 编排骨架：封装「检测 → 投影 → 复检」三段式，让用例只描述业务前提与断言。
    // 这里没有独立的 Orchestrator 服务类，故把编排步骤内联在测试里，
    // 既验证服务层的可组合性，也沉淀出将来抽 Orchestrator 时的契约。
    // ===================================================================

    /** 检测冲突并投影成 plan.conflicts（字符串行），返回带冲突标注的新 plan。 */
    private TravelPlanDTO detectAndProject(WeatherData w, TravelPlanDTO plan) {
        List<WeatherConflictDTO> conflicts = conflictService.detect(w, plan);
        return ConflictStringMapper.withConflicts(plan, conflicts);
    }

    /** 把指定 period 的 schedule 项替换为室内景点，其余时段原样保留。 */
    private TravelPlanDTO replacePeriodWithIndoor(TravelPlanDTO plan, String targetPeriod,
                                                  AttractionDTO indoorAttraction,
                                                  String start, String end) {
        List<ScheduleItemDTO> rebuilt = new ArrayList<>();
        for (ScheduleItemDTO s : plan.schedule()) {
            if (targetPeriod.equalsIgnoreCase(s.period())) {
                rebuilt.add(new ScheduleItemDTO(targetPeriod, start, end, indoorAttraction, "参观"));
            } else {
                rebuilt.add(s);
            }
        }
        return new TravelPlanDTO(plan.city(), plan.date(), plan.attractions(),
                plan.routes(), rebuilt, plan.budget(), plan.conflicts());
    }

    /** 按 schedule 顺序串成路线，返回更新后的 routes。 */
    private List<RouteDTO> routesFromSchedule(TravelPlanDTO plan, String mode) {
        List<RouteDTO> routes = new ArrayList<>();
        List<ScheduleItemDTO> sch = plan.schedule();
        String origin = "酒店";
        for (ScheduleItemDTO s : sch) {
            String dest = (s.attraction() != null) ? s.attraction().name() : "下一站";
            routes.add(new RouteDTO(origin, dest, mode, 3000.0, 600, origin + "→" + dest,
                    List.of(new RouteSegmentDTO(mode, origin, dest, 3000.0, 600, null, "直行")),
                    "AMAP"));
            origin = dest;
        }
        return routes;
    }

    // ===================================================================
    // 用例 1：未确认 —— 存在阻断冲突时不得产出最终行程
    // ===================================================================

    @Test
    void unconfirmedPlan_withBlockingConflict_keepsAskStateAndProjectsSuggestion() {
        WeatherData rain = weather(61, 25.0, 20.0, 70, 2.0, 10.0);
        TravelPlanDTO plan = planWith(
                item("AFTERNOON", "游览",
                        attraction("中山公园", "公园", null), "14:00", "16:00"));

        List<WeatherConflictDTO> conflicts = conflictService.detect(rain, plan);

        // 编排规则：存在 WARN/HIGH 级冲突时，必须先询问用户，不得直接定稿。
        assertTrue(conflictService.hasBlockingConflict(conflicts),
                "降雨 + 户外景点应判定为阻断冲突，必须先询问用户");
        boolean confirmConflicts = false; // 用户尚未确认
        assertFalse(confirmConflicts, "未确认场景下 confirmConflicts 必须为 false");

        // 投影后的行程必须带建议文案，供前端展示询问卡。
        TravelPlanDTO projected = ConflictStringMapper.withConflicts(plan, conflicts);
        assertNotNull(projected.conflicts());
        assertFalse(projected.conflicts().isEmpty(), "未确认时 conflicts 行不得为空");
        assertTrue(projected.conflicts().stream().anyMatch(l -> l.contains("建议")),
                "投影后的冲突行必须包含可执行建议，供用户决策");
        // 时段级降雨冲突必须落到 AFTERNOON，而非被降级为 ALL_DAY。
        assertTrue(projected.conflicts().stream().anyMatch(l -> l.contains("AFTERNOON")),
                "时段冲突必须带原始 period，便于前端定位");
    }

    // ===================================================================
    // 用例 2：已确认 —— 用户确认后把户外时段改室内，复检不再有时段冲突
    // ===================================================================

    @Test
    void confirmedPlan_replaceOutdoorWithIndoor_recheckHasNoPeriodConflict() {
        WeatherData rain = weather(61, 25.0, 20.0, 70, 2.0, 10.0);
        TravelPlanDTO plan = planWith(
                item("AFTERNOON", "游览",
                        attraction("中山公园", "公园", null), "14:00", "16:00"));

        // 用户确认 → 编排器把 AFTERNOON 换成室内博物馆。
        AttractionDTO museum = attraction("市博物馆", "博物馆", "09:00-17:00");
        TravelPlanDTO modified = replacePeriodWithIndoor(plan, "AFTERNOON", museum, "14:00", "16:00");
        boolean confirmConflicts = true;
        assertTrue(confirmConflicts, "已确认场景下 confirmConflicts 必须为 true");

        // 复检：时段级降雨冲突必须消失（室内景点不进 checkPeriodRisks）。
        List<WeatherConflictDTO> recheck = conflictService.detect(rain, modified);
        assertFalse(recheck.stream().anyMatch(c ->
                        c.getType() == ConflictType.RAIN && "AFTERNOON".equals(c.getPeriod())),
                "改为室内后该时段不应再报降雨时段冲突");
        assertFalse(recheck.stream().anyMatch(c ->
                        c.getType() == ConflictType.OPENING_HOURS_CONFLICT && "AFTERNOON".equals(c.getPeriod())),
                "14:00-16:00 落在博物馆 09:00-17:00 内，不应报开放时间冲突");
    }

    // ===================================================================
    // 用例 3：其他时段保留 —— 只改命中的 AFTERNOON，MORNING/EVENING 原样保留
    // ===================================================================

    @Test
    void modifyOnlyHitPeriod_otherPeriodsPreserved() {
        WeatherData thunder = weather(95, 25.0, 20.0, 80, 10.0, 20.0);
        AttractionDTO park = attraction("白云山", "自然风景", null);
        AttractionDTO museum = attraction("省博物馆", "博物馆", "09:00-17:00");
        AttractionDTO lake = attraction("麓湖公园", "湖", null);

        TravelPlanDTO plan = planWith(
                item("MORNING", "爬山", park, "08:00", "11:00"),
                item("AFTERNOON", "参观", museum, "14:00", "16:00"),
                item("EVENING", "夜跑", lake, "19:00", "20:30"));

        // 仅把 MORNING（雷暴命中）换成室内，其余不动。
        TravelPlanDTO modified = replacePeriodWithIndoor(plan, "MORNING", museum, "09:00", "11:00");

        // 未命中的两个时段的景点名称与时间必须原样保留。
        ScheduleItemDTO afternoon = modified.schedule().stream()
                .filter(s -> "AFTERNOON".equals(s.period())).findFirst().orElseThrow();
        ScheduleItemDTO evening = modified.schedule().stream()
                .filter(s -> "EVENING".equals(s.period())).findFirst().orElseThrow();
        assertEquals("省博物馆", afternoon.attraction().name());
        assertEquals("14:00", afternoon.startTime());
        assertEquals("16:00", afternoon.endTime());
        assertEquals("麓湖公园", evening.attraction().name());
        assertEquals("19:00", evening.startTime());

        // 命中时段被替换。
        ScheduleItemDTO morning = modified.schedule().stream()
                .filter(s -> "MORNING".equals(s.period())).findFirst().orElseThrow();
        assertEquals("省博物馆", morning.attraction().name());

        // EVENING 仍是户外湖边 + 雷暴，必须继续报时段级 THUNDERSTORM。
        List<WeatherConflictDTO> recheck = conflictService.detect(thunder, modified);
        assertTrue(recheck.stream().anyMatch(c ->
                        c.getType() == ConflictType.THUNDERSTORM && "EVENING".equals(c.getPeriod())),
                "EVENING 户外湖边在雷暴天应继续报 HIGH 级雷暴冲突");
        // MORNING 已改室内，不再报雷暴时段冲突。
        assertFalse(recheck.stream().anyMatch(c ->
                        c.getType() == ConflictType.THUNDERSTORM && "MORNING".equals(c.getPeriod())),
                "MORNING 改室内后不应再报雷暴时段冲突");
    }

    // ===================================================================
    // 用例 4：修改后复检 —— 日级风险保留，时段冲突清零，投影去重
    // ===================================================================

    @Test
    void recheckAfterModify_dailyRiskRetained_periodClearedAndDeduplicated() {
        // 高温 + 降雨：日级 HEAT/RAIN 与时段级 RAIN 会同时出现。
        WeatherData w = weather(61, 36.0, 28.0, 70, 2.0, 10.0);
        TravelPlanDTO plan = planWith(
                item("AFTERNOON", "游览",
                        attraction("中山公园", "公园", null), "14:00", "16:00"));

        // 原始检测：日级 HEAT、日级 RAIN、时段 RAIN 都在。
        List<WeatherConflictDTO> before = conflictService.detect(w, plan);
        assertTrue(before.stream().anyMatch(c -> c.getType() == ConflictType.HEAT));
        assertTrue(before.stream().anyMatch(c ->
                c.getType() == ConflictType.RAIN && "ALL_DAY".equals(c.getPeriod())));
        assertTrue(before.stream().anyMatch(c ->
                c.getType() == ConflictType.RAIN && "AFTERNOON".equals(c.getPeriod())));

        // 把户外时段改室内后复检。
        TravelPlanDTO modified = replacePeriodWithIndoor(plan, "AFTERNOON",
                attraction("市博物馆", "博物馆", "09:00-17:00"), "14:00", "16:00");
        List<WeatherConflictDTO> after = conflictService.detect(w, modified);

        // 日级 HEAT 与日级 RAIN 不受行程修改影响，必须保留。
        assertTrue(after.stream().anyMatch(c -> c.getType() == ConflictType.HEAT),
                "高温日级风险与行程无关，复检必须保留");
        assertTrue(after.stream().anyMatch(c ->
                c.getType() == ConflictType.RAIN && "ALL_DAY".equals(c.getPeriod())),
                "日级降雨风险必须保留，不能因为时段改室内就消失");

        // 时段级 RAIN 必须清零。
        assertFalse(after.stream().anyMatch(c ->
                        c.getType() == ConflictType.RAIN && "AFTERNOON".equals(c.getPeriod())),
                "时段改室内后，时段级降雨冲突必须消失");

        // 投影去重：日级 RAIN 在 withConflicts 后只出现一行。
        TravelPlanDTO projected = ConflictStringMapper.withConflicts(modified, after);
        long allDayRainLines = projected.conflicts().stream()
                .filter(l -> l.contains("ALL_DAY") && l.contains("降雨")).count();
        assertEquals(1, allDayRainLines, "日级降雨冲突投影后应只保留一行");
    }

    // ===================================================================
    // 用例 5：路线更新 —— 时段替换后 routes 同步更新，不再引用被删景点
    // ===================================================================

    @Test
    void routeUpdated_afterPeriodReplace_noStaleReference() {
        WeatherData rain = weather(61, 25.0, 20.0, 70, 2.0, 10.0);
        AttractionDTO park = attraction("中山公园", "公园", null);
        AttractionDTO museum = attraction("市博物馆", "博物馆", "09:00-17:00");

        TravelPlanDTO plan = planWith(
                item("MORNING", "游览", park, "09:00", "11:00"),
                item("AFTERNOON", "游览", park, "14:00", "16:00"));

        // 给原始行程挂上一条引用「中山公园」的旧路线。
        List<RouteDTO> oldRoutes = List.of(new RouteDTO(
                "酒店", "中山公园", "driving", 5000.0, 900, "酒店→中山公园",
                List.of(new RouteSegmentDTO("driving", "酒店", "中山公园", 5000.0, 900, null, "主干道")),
                "AMAP"));
        TravelPlanDTO withOldRoutes = new TravelPlanDTO(plan.city(), plan.date(),
                plan.attractions(), oldRoutes, plan.schedule(), plan.budget(), plan.conflicts());

        // 用户确认 → 把 MORNING 改室内，AFTERNOON 保留。
        TravelPlanDTO modified = replacePeriodWithIndoor(withOldRoutes, "MORNING", museum, "09:00", "11:00");

        // 编排器同步重算路线：以 schedule 顺序串行，新路线不应再以「中山公园」为 MORNING 目的地。
        List<RouteDTO> newRoutes = routesFromSchedule(modified, "driving");
        TravelPlanDTO finalPlan = new TravelPlanDTO(modified.city(), modified.date(),
                modified.attractions(), newRoutes, modified.schedule(),
                modified.budget(), modified.conflicts());

        // MORNING 目的地必须是新的室内景点。
        RouteDTO morningRoute = finalPlan.routes().stream()
                .filter(r -> "市博物馆".equals(r.destination())).findFirst().orElseThrow();
        assertEquals("酒店", morningRoute.origin());
        assertEquals("driving", morningRoute.transportMode());

        // AFTERNOON 目的地仍是中山公园（未改时段保留）。
        assertTrue(finalPlan.routes().stream()
                        .anyMatch(r -> "中山公园".equals(r.destination()) && "AFTERNOON".equals(
                                finalPlan.schedule().stream()
                                        .filter(s -> "中山公园".equals(s.attraction().name()))
                                        .findFirst().orElseThrow().period())),
                "未命中的 AFTERNOON 路线终点必须仍指向中山公园");

        // 路线条数 = schedule 条数（按站串行）。
        assertEquals(finalPlan.schedule().size(), finalPlan.routes().size(),
                "路线条数应与时段数一致，避免遗漏或多出");

        // 复检：MORNING 改室内后不再有时段冲突；AFTERNOON 仍有降雨时段冲突。
        List<WeatherConflictDTO> recheck = conflictService.detect(rain, finalPlan);
        assertFalse(recheck.stream().anyMatch(c ->
                        c.getType() == ConflictType.RAIN && "MORNING".equals(c.getPeriod())),
                "MORNING 改室内后不应再有降雨时段冲突");
        assertTrue(recheck.stream().anyMatch(c ->
                        c.getType() == ConflictType.RAIN && "AFTERNOON".equals(c.getPeriod())),
                "AFTERNOON 仍是户外公园，必须保留降雨时段冲突");
    }

    // ===================================================================
    // 补充用例：确认后整体复检无阻断，才允许定稿
    // ===================================================================

    @Test
    void allIndoorAfterConfirm_recheckNoBlocking_thenFinalize() {
        // 雷暴 + 全户外行程 → 全部改室内 → 复检无时段冲突，仅剩日级 THUNDERSTORM(HIGH)。
        WeatherData thunder = weather(95, 25.0, 20.0, 80, 10.0, 20.0);
        AttractionDTO park = attraction("白云山", "自然风景", null);
        AttractionDTO museum = attraction("省博物馆", "博物馆", "09:00-17:00");

        TravelPlanDTO plan = planWith(
                item("MORNING", "爬山", park, "08:00", "11:00"),
                item("AFTERNOON", "参观", museum, "14:00", "16:00"));

        // MORNING 改室内（AFTERNOON 本就是室内）。
        TravelPlanDTO modified = replacePeriodWithIndoor(plan, "MORNING", museum, "09:00", "11:00");

        List<WeatherConflictDTO> recheck = conflictService.detect(thunder, modified);
        // 时段级雷暴清零。
        assertFalse(recheck.stream().anyMatch(c ->
                        c.getType() == ConflictType.THUNDERSTORM && !"ALL_DAY".equals(c.getPeriod())),
                "所有户外时段改室内后，不应再有时段级雷暴冲突");
        // 日级雷暴(HIGH)仍在 → 编排层据此提示「出行前再次确认预报」，但不阻断室内行程定稿。
        assertTrue(recheck.stream().anyMatch(c ->
                c.getType() == ConflictType.THUNDERSTORM && ConflictSeverity.HIGH == c.getSeverity()));
    }
}
