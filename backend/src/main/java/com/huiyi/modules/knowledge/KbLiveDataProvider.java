package com.huiyi.modules.knowledge;

import com.huiyi.common.security.CurrentUser;
import com.huiyi.common.security.RoleConstants;
import com.huiyi.modules.dashboard.mapper.DashboardMapper;
import com.huiyi.modules.dashboard.vo.ScaleVO;
import com.huiyi.modules.system.entity.Drug;
import com.huiyi.modules.system.entity.DrugDemand;
import com.huiyi.modules.system.entity.DrugStock;
import com.huiyi.modules.system.entity.SalesLocation;
import com.huiyi.modules.system.mapper.DrugDemandMapper;
import com.huiyi.modules.system.mapper.DrugMapper;
import com.huiyi.modules.system.mapper.DrugStockMapper;
import com.huiyi.modules.system.mapper.SalesLocationMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * KB 动态业务数据注入:补静态知识库答不了的"现在怎么样"类高频提问。
 *
 * 租户真实高频问题里有相当一部分问的是**活的业务数据**(某药还有库存吗、最近有哪些需求单、
 * 平台多大规格),静态文档天然答不了(答了也是陈旧的)。本类按既有 liveScale(平台实时规模)
 * 的架构模式推广:意图正则识别 → 按当前用户**行级**查业务表 → 拼成 preamble 喂给 LLM
 * (资料编号体系之外,作答标「(实时数据)」)。查不到/无权限 → 返回 null,退回纯文档 RAG。
 *
 * 行级口径对齐现有 Controller 的 @RequiresRole:
 * <ul>
 *   <li>库存明细:ADMIN 全部 / COMPANY 仅本药企 / 其余角色不注入(库存是药企私有,医生/游客不可见——
 *       与 DrugStockController 的 ADMIN+COMPANY 一致,防经 AI 侧信道串读);</li>
 *   <li>需求单:ADMIN 全部 / DOCTOR 本人的 / INSTITUTION 本院的 / COMPANY 关联本药企的 /
 *       游客不注入(与 DrugDemandController 的行级过滤一致)。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KbLiveDataProvider {

    private final DashboardMapper dashboardMapper;
    private final DrugMapper drugMapper;
    private final DrugStockMapper stockMapper;
    private final DrugDemandMapper demandMapper;
    private final SalesLocationMapper locationMapper;

    private static final DateTimeFormatter DT = DateTimeFormatter.ofPattern("MM-dd HH:mm");

    /** 平台规模/计数类(原 RagService.COUNT_Q 迁入):"多少个网点/多大规格/一共几种药"。 */
    private static final java.util.regex.Pattern SCALE_Q =
            java.util.regex.Pattern.compile("多少|几个|几[家位名人种间]|数量|总数|共计|共有|一共|统计|规模|数目");
    /** 库存类:"还有货吗/库存还有多少/哪个网点有货/缺不缺"。 */
    private static final java.util.regex.Pattern STOCK_Q =
            java.util.regex.Pattern.compile("库存|有货|没货|缺货|断货|还有多少|还剩多少|够不够");
    /** 需求单类:"最近有什么需求/需求单处理得怎么样"。 */
    private static final java.util.regex.Pattern DEMAND_Q =
            java.util.regex.Pattern.compile("需求单|临床需求|用药需求|用量反馈|需求处理|有哪些需求|什么需求");

    /**
     * 按提问意图构建实时数据 preamble。
     *
     * @return 注入文本;无意图/无权限/查无数据 → null(调用方走纯文档 RAG 或通用知识回退)
     */
    public String preambleFor(String query, CurrentUser u) {
        if (query == null || query.isBlank()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        if (SCALE_Q.matcher(query).find()) {
            String s = scaleText();
            if (s != null) sb.append(s);
        }
        if (STOCK_Q.matcher(query).find()) {
            String s = stockText(query, u);
            if (s != null) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(s);
            }
        }
        if (DEMAND_Q.matcher(query).find()) {
            String s = demandText(u);
            if (s != null) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(s);
            }
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /** 平台实时规模(公开数据,/public/stats 同源)。 */
    private String scaleText() {
        try {
            ScaleVO s = dashboardMapper.scaleStats();
            if (s == null) return null;
            return "平台实时规模(计数以此为准,优先于资料里的旧数字):销售网点 " + s.getLocationCount()
                    + " 家、合作医疗机构 " + s.getInstitutionCount()
                    + " 家、在册医师 " + s.getDoctorCount()
                    + " 人、在管药品 " + s.getDrugCount() + " 种。";
        } catch (Exception e) {
            log.warn("kb live scale query failed: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 某药品实时库存。药品识别:全名命中,或药名去掉尾部剂型字(如"阿莫西林胶囊"→"阿莫西林")命中。
     * 行级:ADMIN 全部 / COMPANY 本药企 / 其余 null(明细不注入)。
     */
    private String stockText(String query, CurrentUser u) {
        if (u == null || u.getRole() == null) return null;
        boolean admin = u.getRole() == RoleConstants.ADMIN;
        boolean company = u.getRole() == RoleConstants.COMPANY && u.getCompanyId() != null;
        if (!admin && !company) {
            return null;   // 库存明细为药企私有数据,医生/机构/游客经 AI 也不可见(与 /stocks 权限一致)
        }
        try {
            List<Drug> drugs = drugMapper.selectList(null);
            List<Drug> matched = new ArrayList<>();
            for (Drug d : drugs) {
                String n = d.getName();
                if (n == null || n.length() < 3) continue;
                if (query.contains(n) || (n.length() >= 4 && query.contains(n.substring(0, n.length() - 2)))) {
                    matched.add(d);
                }
            }
            if (matched.isEmpty()) return null;

            StringBuilder sb = new StringBuilder("实时库存(以此为准):");
            for (Drug d : matched) {
                LambdaQueryWrapper<DrugStock> w = new LambdaQueryWrapper<DrugStock>().eq(DrugStock::getDrugId, d.getId());
                if (company) w.eq(DrugStock::getCompanyId, u.getCompanyId());   // 药企只看自己的
                List<DrugStock> stocks = stockMapper.selectList(w);
                int total = 0, alertCnt = 0, withQty = 0;
                List<String> top = new ArrayList<>();
                for (DrugStock s : stocks) {
                    int q = s.getStockQty() == null ? 0 : s.getStockQty();
                    total += q;
                    withQty += q > 0 ? 1 : 0;
                    if (s.getThreshold() != null && q <= s.getThreshold()) alertCnt++;
                    if (q > 0) top.add(locationName(s.getLocationId()) + " " + q + "件");
                }
                sb.append(d.getName()).append(" 共").append(total).append("件、")
                        .append(withQty).append("家网点有货");
                if (alertCnt > 0) sb.append("、").append(alertCnt).append("家低于预警阈值");
                if (!top.isEmpty()) {
                    sb.append("(").append(String.join("、", top.subList(0, Math.min(3, top.size()))));
                    if (top.size() > 3) sb.append("等");
                    sb.append(")");
                }
                sb.append("。");
            }
            return sb.toString();
        } catch (Exception e) {
            log.warn("kb live stock query failed: {}", e.getMessage());
            return null;
        }
    }

    /** 需求单实时概况(按角色行级):状态计数 + 最近 2 条摘要。 */
    private String demandText(CurrentUser u) {
        if (u == null || u.getRole() == null || u.getRole() == RoleConstants.GUEST) {
            return null;   // 游客不可见业务需求单
        }
        try {
            LambdaQueryWrapper<DrugDemand> w = new LambdaQueryWrapper<DrugDemand>()
                    .orderByDesc(DrugDemand::getCreateTime).last("limit 200");
            switch (u.getRole()) {
                case RoleConstants.DOCTOR -> {
                    if (u.getDoctorId() == null) return null;
                    w.eq(DrugDemand::getDoctorId, u.getDoctorId());
                }
                case RoleConstants.INSTITUTION -> {
                    if (u.getInstitutionId() == null) return null;
                    w.eq(DrugDemand::getInstitutionId, u.getInstitutionId());
                }
                case RoleConstants.COMPANY -> {
                    if (u.getCompanyId() == null) return null;
                    w.eq(DrugDemand::getCompanyId, u.getCompanyId());
                }
                default -> { /* ADMIN 全量 */ }
            }
            List<DrugDemand> list = demandMapper.selectList(w);
            long pending = list.stream().filter(d -> d.getStatus() != null && d.getStatus() == 0).count();
            long doing = list.stream().filter(d -> d.getStatus() != null && d.getStatus() == 1).count();
            long urgent = list.stream().filter(d -> d.getUrgency() != null && d.getUrgency() == 2
                    && d.getStatus() != null && d.getStatus() <= 1).count();
            StringBuilder sb = new StringBuilder("需求单实时概况(以此为准):共").append(list.size())
                    .append("条,待处理").append(pending).append("、处理中").append(doing)
                    .append("、待处理中的紧急").append(urgent).append("条");
            list.stream().limit(2).forEach(d -> sb.append(";最近《").append(d.getDrugName() == null ? "?" : d.getDrugName())
                    .append("(").append(d.getUrgency() != null && d.getUrgency() == 2 ? "紧急" : "一般")
                    .append(",").append(statusLabel(d.getStatus())).append(",")
                    .append(d.getCreateTime() == null ? "" : DT.format(d.getCreateTime())).append(")"));
            sb.append("。");
            return sb.toString();
        } catch (Exception e) {
            log.warn("kb live demand query failed: {}", e.getMessage());
            return null;
        }
    }

    private static String statusLabel(Integer s) {
        if (s == null) return "未知";
        return switch (s) {
            case 0 -> "待处理";
            case 1 -> "处理中";
            case 2 -> "已满足";
            case 3 -> "已驳回";
            case 4 -> "已撤回";
            default -> "未知";
        };
    }

    private String locationName(Long id) {
        if (id == null) return "未知网点";
        SalesLocation l = locationMapper.selectById(id);
        return l == null || l.getName() == null ? "未知网点" : l.getName();
    }
}
