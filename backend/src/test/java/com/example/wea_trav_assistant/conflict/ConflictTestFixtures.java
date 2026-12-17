package com.example.wea_trav_assistant.conflict;

import com.example.wea_trav_assistant.dto.AttractionDTO;
import com.example.wea_trav_assistant.dto.ScheduleItemDTO;
import com.example.wea_trav_assistant.dto.TravelPlanDTO;
import com.example.wea_trav_assistant.dto.WeatherData;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 冲突模块测试共享 fixture。
 *
 * <p>提取自 {@link WeatherConflictServiceTest} 中原本内联的 weather / attraction /
 * item / planWith 构造方法，让「天气冲突单元测试」与「行程修改编排测试」共用同一套
 * 天气与行程样本，避免 fixture 漂移导致两条测试链路对同一阈值/同一景点分类产生不同判定。
 *
 * <p>约定：
 * <ul>
 *   <li>城市固定为「广州」、日期固定为 2026-11-06，与既有用例保持一致；</li>
 *   <li>attraction 的 poiId/坐标/source 固定，只暴露 name/category/openingHours 三个变量；</li>
 *   <li>planWith 只装 schedule，attractions/routes/budget/conflicts 留空，由调用方按需补充。</li>
 * </ul>
 */
class ConflictTestFixtures {

    /** 构造一份 WeatherData，所有字段显式传入，缺失即 null。 */
    WeatherData weather(Integer code, Double max, Double min,
                        Integer rainProb, Double rain, Double wind) {
        WeatherData w = new WeatherData();
        w.setCity("广州");
        w.setDate(LocalDate.of(2026, 11, 6));
        w.setWeatherCode(code);
        w.setMaxTemp(max);
        w.setMinTemp(min);
        w.setPrecipitationProbability(rainProb);
        w.setPrecipitation(rain);
        w.setWindSpeed(wind);
        w.setSource("Open-Meteo");
        return w;
    }

    /** 构造一个景点，poiId/坐标固定，只变 name/category/openingHours。 */
    AttractionDTO attraction(String name, String category, String openingHours) {
        return new AttractionDTO(
                "poi-1", name, "地址", "广州", category,
                113.0, 23.0, null, openingHours, "AMAP");
    }

    /** 构造一个 schedule 项。 */
    ScheduleItemDTO item(String period, String activity,
                         AttractionDTO attraction, String start, String end) {
        return new ScheduleItemDTO(period, start, end, attraction, activity);
    }

    /** 用给定 schedule 项组装一个最小 TravelPlanDTO（其余集合留空）。 */
    TravelPlanDTO planWith(ScheduleItemDTO... items) {
        List<ScheduleItemDTO> schedule = new ArrayList<>();
        for (ScheduleItemDTO i : items) schedule.add(i);
        return new TravelPlanDTO(
                "广州", "2026-11-06",
                new ArrayList<>(), new ArrayList<>(),
                schedule, null, new ArrayList<>());
    }
}
