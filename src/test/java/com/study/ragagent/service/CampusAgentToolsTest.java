package com.study.ragagent.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class CampusAgentToolsTest {
    private final CampusAgentTools tools = new CampusAgentTools();

    @ParameterizedTest
    @CsvSource({"2.5, 班主任, false", "3, 院系教学负责人, false", "14, 院系教学负责人, false",
            "14.5, 院系教学负责人, true"})
    void determinesPersonalLeaveApprovalAndTwoWeekBoundary(String days, String approver, boolean overTwoWeeks) {
        var result = tools.checkLeaveApproval(new BigDecimal(days), "事假");
        assertThat(result).containsEntry("approval", approver)
                .containsEntry("materials", List.of("本人提出书面申请"));
        assertThat(result.get("notice").toString().contains("本次事假超过两周")).isEqualTo(overTwoWeeks);
    }

    @Test
    void sickLeaveRequiresDiagnosisAndUsesSameApprovalBoundary() {
        var result = tools.checkLeaveApproval(new BigDecimal("15"), "病假");
        assertThat(result).containsEntry("approval", "院系教学负责人")
                .containsEntry("materials", List.of("本人提出书面申请", "校医院或者二级甲等以上医院出具的诊断证明"));
        assertThat(result.get("notice").toString()).doesNotContain("两周");
    }

    @Test
    void rejectsInvalidLeaveFields() {
        assertFieldError(tools.checkLeaveApproval(BigDecimal.ZERO, "事假"), "days", "大于 0");
        assertFieldError(tools.checkLeaveApproval(BigDecimal.ONE, "其他"), "leaveType", "事假或病假");
    }

    @ParameterizedTest
    @CsvSource({"0, 300, 0.00%, false", "99.999, 300, 33.33%, false", "100, 300, 33.33%, true",
            "100.001, 300, 33.33%, true", "0.5, 1.5, 33.33%, true", "300, 300, 100.00%, true"})
    void testsExactAttendanceRatioBeforeRoundingDisplay(String missed, String total, String percent, boolean reached) {
        var result = tools.checkAttendanceWarning(new BigDecimal(missed), new BigDecimal(total));
        assertThat(result).containsEntry("thresholdReached", reached).containsEntry("percentage", percent);
        assertThat(result.get("notice").toString()).contains(reached ? "应当休学" : "尚未达到");
    }

    @Test
    void returnsFieldLevelCorrectionsForInvalidHours() {
        assertFieldError(tools.checkAttendanceWarning(BigDecimal.ZERO, BigDecimal.ZERO), "totalHours", "大于 0");
        assertFieldError(tools.checkAttendanceWarning(BigDecimal.ONE, null), "totalHours", "课程总学时");
        assertFieldError(tools.checkAttendanceWarning(BigDecimal.valueOf(-1), BigDecimal.TEN), "missedHours", "累计缺课学时");
        assertFieldError(tools.checkAttendanceWarning(BigDecimal.TEN, BigDecimal.ONE), "missedHours", "totalHours");
        var callback = List.of(tools.callbacks()).stream()
                .filter(tool -> tool.getToolDefinition().name().equals("checkAttendanceWarning")).findFirst().orElseThrow();
        assertThat(callback.call("{\"missedHours\":5,\"totalHours\":0}"))
                .contains("\"field\":\"totalHours\"", "大于 0");
    }

    @Test
    void queriesExistingContactByAliasAndHandlesEmptyAndUnknownQueries() {
        assertThat(tools.queryCampusContacts(" 心理中心电话 ")).singleElement().satisfies(contact -> {
            assertThat(contact.name()).isEqualTo("学生心理发展指导中心");
            assertThat(contact.location()).contains("404");
            assertThat(contact.phone()).isEqualTo("010-62782007");
            assertThat(contact.scope()).contains("心理咨询");
            assertThat(contact.source()).startsWith("https://www.tsinghua.edu.cn/");
        });
        assertThat(tools.queryCampusContacts("")).hasSize(6);
        assertThat(tools.queryCampusContacts("不存在的部门")).isEmpty();
    }

    private void assertFieldError(Map<String, Object> result, String field, String hint) {
        assertThat(result.get("error")).isInstanceOfSatisfying(Map.class, error -> {
            assertThat(error.get("field")).isEqualTo(field);
            assertThat(error.get("message").toString()).contains(hint);
        });
    }
}
