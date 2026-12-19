package com.study.ragagent.service;

import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

@Component
public class CampusAgentTools {
    private static final BigDecimal THREE = BigDecimal.valueOf(3);
    private static final BigDecimal TWO_WEEKS = BigDecimal.valueOf(14);

    private static final List<Contact> CONTACTS = List.of(
            new Contact("教务处学籍管理办公室", "李兆基科技大楼 B329-1", "010-62785581",
                    "本科生学籍、转专业、毕业资格", "教务,学籍,转专业,毕业",
                    "https://www.tsinghua.edu.cn/jwc/info/1071/1198.htm"),
            new Contact("学生部（处）事务办公室", "李兆基科技大楼 B330-1", "010-62782028",
                    "学生事务、资助咨询", "学生处,学生部,资助,助学",
                    "https://www.tsinghua.edu.cn/xsb/lxwm.htm"),
            new Contact("学生社区管理服务中心", "学生服务中心 C 楼 331", "010-62782461",
                    "学生公寓与住宿服务", "宿管,宿舍,公寓,住宿,社区",
                    "https://www.tsinghua.edu.cn/xssqglfwzx/info/1045/1178.htm"),
            new Contact("学生心理发展指导中心", "紫荆公寓学生综合服务楼 404", "010-62782007",
                    "心理咨询与心理健康指导", "心理,咨询,心理中心",
                    "https://www.tsinghua.edu.cn/xsb/lxwm.htm"),
            new Contact("保卫处校园安全指挥中心", "清华大学校内中南部保卫处", "010-62782001 / 010-62799119",
                    "校园安全与报警求助", "保卫,安保,报警",
                    "https://peace.tsinghua.edu.cn/bmgk/kszn.htm"),
            new Contact("校医院急诊", "清华大学校内，近西北门", "010-62782185",
                    "校内急诊医疗服务", "校医,医院,急诊,医疗",
                    "https://www.tsinghua.edu.cn/zjqh/syxx/fwxx.htm"));

    private final ToolCallback[] callbacks = ToolCallbacks.from(this);

    ToolCallback[] callbacks() {
        return callbacks;
    }

    @Tool(description = "按部门名称或业务查询清华大学部门的地点、电话和业务范围，传空字符串列出全部")
    public List<CampusContact> queryCampusContacts(@ToolParam(description = "部门名或业务关键词") String keyword) {
        String query = keyword == null ? "" : keyword.strip();
        return CONTACTS.stream().filter(c -> query.isEmpty() || c.name().contains(query) || c.scope().contains(query)
                        || Arrays.stream(c.aliases().split(",")).anyMatch(query::contains))
                .map(c -> new CampusContact(c.name(), c.location(), c.phone(), c.scope(), c.source())).toList();
    }

    @Tool(description = "根据清华大学本科生学籍管理规定第十一条，查询指定请假天数与假别的审批人、材料和期限提示")
    public Map<String, Object> checkLeaveApproval(
            @ToolParam(description = "请假的实际天数，须大于 0，允许半天等小数") BigDecimal days,
            @ToolParam(description = "假别，只能填事假或病假") String leaveType) {
        if (days == null || days.signum() <= 0) return invalid("days", "请提供大于 0 的请假天数。");
        String type = leaveType == null ? "" : leaveType.strip();
        boolean sick = "病假".equals(type);
        if (!sick && !"事假".equals(type)) return invalid("leaveType", "请确认假别并填写事假或病假。");

        String approval = days.compareTo(THREE) < 0 ? "班主任" : "院系教学负责人";
        List<String> materials = sick
                ? List.of("本人提出书面申请", "校医院或者二级甲等以上医院出具的诊断证明")
                : List.of("本人提出书面申请");
        String notice = "请假期满应及时销假，需要续假应办理续假手续。";
        if (!sick) {
            notice = (days.compareTo(TWO_WEEKS) > 0
                    ? "本次事假超过两周。事假一般不得超过两周，请先向院系确认如何办理。"
                    : "事假一般不得超过两周。") + notice;
        }
        return Map.of("approval", approval, "materials", materials, "notice", notice,
                "source", "《清华大学本科生学籍管理规定》第十一条");
    }

    @Tool(description = "根据清华大学本科生学籍管理规定第二十六条，判断一学期病事假累计缺课是否达到学期总学时三分之一")
    public Map<String, Object> checkAttendanceWarning(
            @ToolParam(description = "同一学期因病假和事假累计缺课的学时，不能小于 0 或超过总学时") BigDecimal missedHours,
            @ToolParam(description = "该学期全部课程总学时，必须大于 0，与缺课学时使用相同单位") BigDecimal totalHours) {
        if (totalHours == null || totalHours.signum() <= 0) return invalid("totalHours", "请提供大于 0 的该学期课程总学时。");
        if (missedHours == null || missedHours.signum() < 0 || missedHours.compareTo(totalHours) > 0) {
            return invalid("missedHours", "请提供介于 0 和 totalHours 之间（含边界）的病假、事假累计缺课学时。");
        }

        boolean thresholdReached = missedHours.multiply(THREE).compareTo(totalHours) >= 0;
        String percentage = missedHours.movePointRight(2).divide(totalHours, 2, RoundingMode.HALF_UP) + "%";
        String notice = thresholdReached
                ? "已达到或超过三分之一，应当休学。经学校批准后休学，学校予以保留学籍。"
                : "按已提供的学时计算，尚未达到三分之一休学阈值。";
        return Map.of("thresholdReached", thresholdReached, "percentage", percentage, "notice", notice,
                "source", "《清华大学本科生学籍管理规定》第二十六条");
    }

    private static Map<String, Object> invalid(String field, String message) {
        return Map.of("error", Map.of("field", field, "message", message));
    }

    private record Contact(String name, String location, String phone, String scope, String aliases, String source) {}
    public record CampusContact(String name, String location, String phone, String scope, String source) {}
}
