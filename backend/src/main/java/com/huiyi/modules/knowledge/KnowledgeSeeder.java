package com.huiyi.modules.knowledge;

import com.huiyi.common.entity.BaseEntity;
import com.huiyi.modules.knowledge.dto.KbIngestDTO;
import com.huiyi.modules.knowledge.model.KnowledgeDocument;
import com.huiyi.modules.system.entity.City;
import com.huiyi.modules.system.entity.CompanyPolicy;
import com.huiyi.modules.system.entity.Department;
import com.huiyi.modules.system.entity.Drug;
import com.huiyi.modules.system.entity.EssentialMaterial;
import com.huiyi.modules.system.entity.MedicalInstitution;
import com.huiyi.modules.system.entity.PharmaCompany;
import com.huiyi.modules.system.entity.SalesLocation;
import com.huiyi.modules.system.mapper.CityMapper;
import com.huiyi.modules.system.mapper.CompanyPolicyMapper;
import com.huiyi.modules.system.mapper.DepartmentMapper;
import com.huiyi.modules.system.mapper.DrugMapper;
import com.huiyi.modules.system.mapper.EssentialMaterialMapper;
import com.huiyi.modules.system.mapper.MedicalInstitutionMapper;
import com.huiyi.modules.system.mapper.PharmaCompanyMapper;
import com.huiyi.modules.system.mapper.SalesLocationMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

/**
 * 从业务表自动建库:管理员一键把现有业务数据(药品/必备材料/政策公告/药企/机构/科室/网点)
 * 批量向量化灌进 RAG 知识库,并按数据自然归属打**行级 scope** 标签——免去手动导入。
 *
 * 复用 {@link KnowledgeService#ingest}(切块+嵌入+去重+落库),不重造 RAG 管线。
 *
 * scope 规则(用户定「按归属隔离」):
 * <ul>
 *   <li>必备材料 / 药品 / 医保政策(type=1) / 药企·机构主数据 → GLOBAL(全员)</li>
 *   <li>药企公告·价格政策(type=2/3) / 销售网点 → COMPANY:{companyId}(本药企+管理员)</li>
 *   <li>科室 → INSTITUTION:{institutionId}(本机构+管理员,医师同院)</li>
 * </ul>
 *
 * 重建语义:先清旧业务文档(保留 manual 手导),再逐表灌。ingest 按 text SHA-256 去重,
 * 故同表内内容完全相同的行只入一次;字段变化的记录因文本变会重新灌入,旧版已开头整体清掉,不残留。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeSeeder {

    private final KnowledgeService knowledgeService;
    private final DrugMapper drugMapper;
    private final EssentialMaterialMapper essentialMaterialMapper;
    private final CompanyPolicyMapper companyPolicyMapper;
    private final PharmaCompanyMapper pharmaCompanyMapper;
    private final MedicalInstitutionMapper medicalInstitutionMapper;
    private final DepartmentMapper departmentMapper;
    private final SalesLocationMapper salesLocationMapper;
    private final CityMapper cityMapper;

    /** 业务来源标识(= KbIngestDTO.sourceType);rebuild 据此清旧、保留 manual 手导。 */
    private static final Set<String> BUSINESS_SOURCES = Set.of(
            "drug", "essential_material", "company_policy",
            "pharma_company", "medical_institution", "department", "sales_location",
            "platform_doc");

    private static final Long SYSTEM_USER = 0L;   // 系统自动建库的 createdBy

    /** 全量重建:清旧业务文档 → 逐表灌库。返回统计 {removedOld, docs, byType}。 */
    public Map<String, Object> rebuild() {
        int removed = clearBusinessDocs();
        Map<String, Long> byType = new LinkedHashMap<>();
        int docs = 0;
        docs += tally("平台文档", byType, seedPlatformDocs());
        docs += tally("必备材料", byType, seedEssentialMaterial());
        docs += tally("药品", byType, seedDrug());
        docs += tally("政策公告", byType, seedCompanyPolicy());
        docs += tally("药企", byType, seedPharmaCompany());
        docs += tally("机构", byType, seedMedicalInstitution());
        docs += tally("科室", byType, seedDepartment());
        docs += tally("网点", byType, seedSalesLocation());

        Map<String, Object> stat = new LinkedHashMap<>();
        stat.put("removedOld", removed);
        stat.put("docs", docs);
        stat.put("byType", byType);
        log.info("kb rebuild done: removedOld={} docs={} byType={}", removed, docs, byType);
        return stat;
    }

    /** 清除所有"业务来源"文档(manual 手导保留)。返回清除数。 */
    private int clearBusinessDocs() {
        int n = 0;
        for (KnowledgeDocument d : knowledgeService.listDocs()) {
            if (BUSINESS_SOURCES.contains(d.getSourceType())) {
                knowledgeService.deleteDoc(d.getId());
                n++;
            }
        }
        return n;
    }

    // ---- 各业务表 → 知识文档(拼描述性文本 + 定 scope)----

    /**
     * 平台自述文档(平台介绍/注册登录/业务流程/FAQ):租户进入系统的第一问往往是"你们是干嘛的、怎么用",
     * 而非某个具体药品——不灌这几篇,新用户的前几个提问全部落空到通用知识。GLOBAL 全员可见,
     * sourceType=platform_doc 随 rebuild 刷新(内容改动后重灌即生效)。
     */
    private int seedPlatformDocs() {
        int n = 0;
        ingest("platform_doc", "平台介绍-慧医云是什么",
                """
                慧医云(HUIYI CLOUD)是一个 B 端数字医疗服务平台,打通药品供应链全链路:药企铺货 → \
                医疗机构/医师反馈临床用药需求 → 药企响应补货 → 销售网点出库销售 → 库存预警与台账对账。
                平台五类角色:系统管理员(运营全局)、医药公司用户(管理自家药品/库存/网点/政策)、\
                医疗机构管理员(管理本院科室与医师)、医师(提交临床用药需求与用量反馈)、游客(只读浏览公开数据)。
                核心能力:药品目录与库存管理、临床需求闭环、销售网点地图、政策公告、必备材料查询、\
                本地知识库 AI 问答(本助手)。""",
                "GLOBAL", "platform-intro");
        n++;
        ingest("platform_doc", "指南-注册与登录",
                """
                登录方式:账号密码登录(正式账号),登录页有滑块人机验证;游客可免注册领取临时令牌体验只读功能(有效期 2 小时)。
                账号由管理员或对应角色创建:药企账号由管理员创建并关联公司;机构账号由管理员创建并关联医院;\
                医师账号由所属机构管理员创建。忘记密码请联系平台管理员重置。
                游客可浏览:公开统计、药品目录、政策公告、必备材料,并可使用本 AI 助手提问公共知识;\
                涉及租户私有数据(药企价格政策、院内科室、库存)游客与外部租户不可见。""",
                "GLOBAL", "platform-guide-login");
        n++;
        ingest("platform_doc", "指南-核心业务流程",
                """
                供需闭环流程:
                1. 药企入驻:管理员创建药企与账号(审核通过后可登录),维护药品目录,给各销售网点铺货(初始化库存与售价)。
                2. 需求提交:医师在"临床需求"页提交用药需求或用量反馈(可标紧急),本院机构管理员可查看本院全部需求。
                3. 需求处理:药企在需求池认领/关联本公司后处理(补货、答复),医师可看到处理状态与回复。
                4. 销售与库存:网点销售出库自动扣库存、生成销售台账;库存低于阈值触发预警,药企补货入库。
                5. 台账对账:入库-出库-库存自动对账,不平即告警,管理员可查全链路操作日志。
                各环节入口:药企用"药品/库存/网点/政策"菜单,医师用"临床需求"菜单,机构用"科室/医师"菜单。""",
                "GLOBAL", "platform-guide-flow");
        n++;
        ingest("platform_doc", "FAQ-常见问题",
                """
                问:AI 助手能答什么?答:药品知识、医保政策、报销必备材料、药企/机构/网点信息、平台功能与操作流程;\
                问库存数、需求单进度等实时数据时,答案会标注(实时数据),以页面为准。
                问:为什么有的问题我看不到、同事能看到?答:知识库按归属行级隔离——药企私有政策仅本药企可见,\
                院内科室仅本院可见;登录身份不同,可见范围不同。
                问:答案里的 [1][2] 是什么?答:可点击的来源出处,点击可查看命中的原文片段,答案可溯源。
                问:AI 说"知识库暂无该数据"是什么意思?答:该信息不在知识库且非可注入的实时数据;\
                涉及平台业务的动态数据请到对应业务页面查看,通用医学常识可换个问法再试。
                问:回答不满意怎么办?答:换具体一点的问法(带上药品名/机构名/城市名),或联系管理员补充知识库文档。""",
                "GLOBAL", "platform-faq");
        n++;
        // 长文档(>1200 字):用于验证"子父两级切块"——先按 parent-size=1200 切父块,再在父块内按 500/60 切子块;
        // 检索命中子块后返回其所属父块全文,保证长文的分节上下文不被拦腰截断。同时作为平台各角色操作手册的真实知识源。
        ingest("platform_doc", "指南-平台操作手册(分角色)",
                """
                慧医云平台操作手册(分角色使用指南)

                一、账号与权限说明。平台按角色划分功能边界:系统管理员负责全局运营、账号管理与知识库维护;医药公司用户维护本公司药品目录、库存、销售网点与政策公告;医疗机构管理员维护本院科室与医师账号;医师提交临床用药需求与用量反馈;游客只读浏览公开数据。所有账号由上级角色创建:药企账号与机构账号由系统管理员创建并分配所属公司或医院,医师账号由所属医疗机构管理员创建并绑定本科室,创建后默认启用。账号连续多次输错密码会被临时锁定,可等待自动解锁或联系上级管理员重置密码,重置后使用初始密码登录并尽快修改。

                二、医药公司用户操作流程。登录后进入工作台可查看看板与待办。在"药品目录"页可新增或编辑药品,填写名称、规格、剂型、生产企业和批准文号;在"库存管理"页可对销售网点铺货、补货入库或查看库存预警;在"销售网点"页维护网点名称、城市、地址、联系人与联系电话,并在地图上展示位置;在"政策公告"页发布医保政策、药企公告或价格政策,其中药企公告与价格政策仅本公司和管理员可见。销售出库会自动扣减库存并生成台账,若入库、出库与结存不平系统会告警提示核对。

                三、医疗机构管理员操作流程。登录后在"科室管理"页维护本院科室名称;在"医师管理"页创建本院医师账号、分配所属科室,并可重置密码、启用或停用账号。管理员可查看本院全部医师提交的用药需求与反馈,并按紧急程度与处理状态筛选,便于院内汇总上报。

                四、医师操作流程。医师登录后在"临床需求"页提交用药需求或用量反馈,选择药品、填写数量与说明;标记为紧急的需求会优先展示给院内管理员和药企;提交后可在列表中查看处理状态与药企回复,状态包括待处理、已处理与已驳回。医师仅能查看本人提交的记录和本院可见的药品与政策信息,不能访问其他医疗机构的数据,也不能查看药企库存明细。

                五、游客与知识库问答说明。游客可点击登录页的游客入口领取临时令牌,有效期两小时,仅可只读浏览公开统计、药品目录、政策公告与必备材料,并可向知识库 AI 助手提问公共知识。AI 助手回答会列出引用来源编号 [1][2],点击可核对原文;涉及库存、需求单进度等实时数据时,答案会标注(实时数据)并提示以业务页面为准;当知识库没有相关资料时,助手会明确说明暂无数据或拒绝回答,不会编造出处。若对回答有疑问,可换用包含药品名、机构名或城市名的更具体问法重新提问。

                六、常见问题与排查。若页面数据为空,请先确认当前账号的角色与所属租户是否正确;若看不到某篇政策,请确认其为公开医保政策还是某药企私有公告;若登录提示账号锁定,请等待锁定时间结束或由管理员重置;若知识库回答与页面不一致,以业务页面的实时数据为准,并可联系管理员执行知识库重建,使最新业务数据重新进入索引。

                七、数据安全与审计说明。平台所有敏感操作均记录操作日志,包括登录、账号创建与停用、密码重置、药品与库存变更、政策发布以及知识库文档删除与重建;管理员可按时间范围与操作人查询审计记录,用于事后追溯。账号密码使用不可逆哈希存储,任何页面和接口都不会返回明文密码;登录会话使用带有效期的令牌,管理员停用账号或重置密码后旧会话立即失效。知识库问答同样遵循行级权限隔离:检索阶段按当前用户可见的数据范围过滤文档,药企私有政策、院内科室与库存信息不会出现在无权限用户的来源列表中;回答中的引用编号与来源列表一一对应,便于核对原文。涉及个人隐私或系统内部数据的导出请求会被拒绝,如需批量数据请联系系统管理员走正式的数据申请流程。
                """,
                "GLOBAL", "platform-manual");
        n++;
        return n;
    }

    private int seedEssentialMaterial() {
        int n = 0;
        for (EssentialMaterial m : essentialMaterialMapper.selectList(null)) {
            if (isBlank(m.getContent())) continue;
            String text = fields("类别", m.getCategory(), "名称", m.getName()) + "\n" + m.getContent();
            ingest("essential_material", "必备材料-" + m.getName(), text, "GLOBAL", id(m));
            n++;
        }
        return n;
    }

    /** 常见药品 → 说明书要点(适应症/用法/注意)。drug 表只有规格/批文等注册信息,不补则
     *  "这药怎么吃、有什么禁忌"全靠 LLM 现场用通用知识编且不可溯源(与 DEPT_SCOPE 同理,
     *  把标准药品知识固化进知识库,答案有据可依)。按药品名精确匹配,未命中保持原样。
     *  内容取各药标准说明书要点,课程演示用途;具体用药仍以实际说明书和医嘱为准(文档中已注明)。 */
    private static final Map<String, String> DRUG_INFO = Map.ofEntries(
            Map.entry("阿莫西林胶囊", "适应症:青霉素类抗生素,用于敏感菌引起的呼吸道、尿路、皮肤软组织等感染 | 用法用量:口服一次0.5g,每6~8小时一次 | 注意事项:青霉素过敏者禁用,用前须询问过敏史,尊医嘱"),
            Map.entry("布洛芬片", "适应症:解热镇痛抗炎药,缓解轻中度疼痛(头痛、牙痛、关节痛、肌肉痛、痛经)及感冒发热 | 用法用量:口服一次0.2~0.4g,需要时间隔4~6小时重复,24小时不超过4次 | 注意事项:对非甾体抗炎药过敏、活动性消化道溃疡或出血者禁用,孕妇哺乳期慎用"),
            Map.entry("阿司匹林", "适应症:解热镇痛抗炎,小剂量用于抑制血小板聚集 | 用法用量:解热镇痛一次0.3~0.6g,一日3次;抗血小板遵医嘱小剂量 | 注意事项:对水杨酸类过敏、活动性溃疡、血友病者禁用,儿童病毒感染慎用"),
            Map.entry("氨氯地平片", "适应症:钙通道阻滞剂,用于高血压、冠心病心绞痛 | 用法用量:口服一次5mg,一日1次,可增至10mg | 注意事项:低血压、肝功能不全者慎用,避免与葡萄柚汁同服"),
            Map.entry("二甲双胍片", "适应症:双胍类降糖药,2型糖尿病一线用药(尤其超重者) | 用法用量:口服一次0.5g,一日2~3次,餐时或餐后服减少胃肠反应 | 注意事项:严重肝肾功能不全、酗酒者禁用,碘造影检查前后48小时暂停"),
            Map.entry("硝苯地平控释片", "适应症:钙通道阻滞剂,用于高血压、心绞痛 | 用法用量:口服一次30mg,一日1次,整片吞服不可嚼碎 | 注意事项:低血压者慎用,可能出现踝部水肿、面部潮红"),
            Map.entry("奥美拉唑肠溶胶囊", "适应症:质子泵抑制剂,用于胃十二指肠溃疡、反流性食管炎、幽门螺杆菌根除联合用药 | 用法用量:口服一次20mg,一日1~2次,晨起吞服 | 注意事项:长期使用关注镁水平与骨折风险,怀疑胃恶性肿瘤应先排除"),
            Map.entry("蓝芩口服液", "适应症:清热解毒、利咽消肿,用于急性咽炎肺胃实热证所致咽痛咽干 | 用法用量:口服一次10ml,一日3次 | 注意事项:脾虚大便溏者慎用,孕妇慎用,忌烟酒辛辣"),
            Map.entry("板蓝根颗粒", "适应症:清热解毒、凉血利咽,用于病毒性感冒引起的咽喉肿痛 | 用法用量:开水冲服一次5~10g,一日3~4次 | 注意事项:风寒感冒不适用,糖尿病患者选无糖型,脾虚便溏慎用"),
            Map.entry("胃苏颗粒", "适应症:理气消胀、和胃止痛,用于气滞型胃脘痛(胃胀、嗳气) | 用法用量:开水冲服一次5g,一日3次,15天一疗程 | 注意事项:孕妇忌服,忌生冷油腻"),
            Map.entry("右美沙芬片", "适应症:中枢性镇咳药,用于干咳 | 用法用量:口服一次15~30mg,一日3次 | 注意事项:痰多者应在医生指导下与祛痰药合用,服药期间避免饮酒,驾驶员慎用"));

    private int seedDrug() {
        int n = 0;
        for (Drug d : drugMapper.selectList(null)) {
            // DRUG_INFO 值本身已是"标签:值 | …"格式,直接作为第二行;未命中(新药/脏数据)无第二行,保持纯注册信息
            String info = DRUG_INFO.get(d.getName() == null ? "" : d.getName().trim());
            String text = fields("药品", d.getName(), "规格", d.getSpecification(), "剂型", d.getDosageForm(),
                    "生产企业", d.getProducer(), "批准文号", d.getApprovalNo())
                    + (info == null ? "" : "\n" + info)
                    + "\n(具体用药以实际说明书和医嘱为准)";
            ingest("drug", "药品-" + d.getName(), text, "GLOBAL", id(d));
            n++;
        }
        return n;
    }

    private int seedCompanyPolicy() {
        int n = 0;
        LocalDate today = LocalDate.now();
        for (CompanyPolicy p : companyPolicyMapper.selectList(null)) {
            if (isBlank(p.getContent())) continue;
            if (p.getExpireDate() != null && p.getExpireDate().isBefore(today)) continue;   // 已失效不灌
            String label = policyLabel(p.getPolicyType());
            // type=1 医保政策=全员公共;其余=本药企私有;无 companyId 退化为公共(极少)
            String scope = (p.getPolicyType() != null && p.getPolicyType() == 1)
                    ? "GLOBAL"
                    : (p.getCompanyId() != null ? "COMPANY:" + p.getCompanyId() : "GLOBAL");
            String text = "【" + label + "】" + nullToEmpty(p.getTitle()) + "\n" + p.getContent();
            ingest("company_policy", label + "-" + nullToEmpty(p.getTitle()), text, scope, id(p));
            n++;
        }
        return n;
    }

    private int seedPharmaCompany() {
        int n = 0;
        for (PharmaCompany c : pharmaCompanyMapper.selectList(null)) {
            if (c.getAuditStatus() == null || c.getAuditStatus() != 1) continue;   // 仅正常态
            String text = fields("药企", c.getName(), "信用代码", c.getCreditCode(), "许可证号", c.getLicenseNo(), "地址", c.getAddress());
            ingest("pharma_company", "药企-" + c.getName(), text, "GLOBAL", id(c));
            n++;
        }
        return n;
    }

    private int seedMedicalInstitution() {
        int n = 0;
        for (MedicalInstitution i : medicalInstitutionMapper.selectList(null)) {
            if (i.getAuditStatus() == null || i.getAuditStatus() != 1) continue;
            String text = fields("医疗机构", i.getName(), "地址", i.getAddress());
            ingest("medical_institution", "机构-" + i.getName(), text, "GLOBAL", id(i));
            n++;
        }
        return n;
    }

    /** 常见科室 → 诊疗范围描述。department 表只有名字没有介绍,不补则文档仅"机构:x | 科室:y"十余字,
     *  RAG 对"某科室看什么病"无据可依,LLM 只能现场用通用知识编(答案与来源脱节)。
     *  把诊疗范围固化进知识库文本 = 变成可溯源的库内容;未命中的科室名(含脏数据)自动跳过,保持原样。 */
    private static final Map<String, String> DEPT_SCOPE = Map.of(
            "内科", "主要诊治呼吸、消化、心血管、内分泌等系统的常见病、多发病及慢性病,如感冒、肺炎、胃炎、高血压、糖尿病",
            "外科", "主要诊治阑尾炎、疝、胆结石、体表肿物等需手术处理的疾病,以及外伤清创缝合",
            "心内科", "主要诊治冠心病、高血压、心力衰竭、心律失常、心肌病等心血管系统疾病",
            "儿科", "主要诊治儿童感冒、发热、咳嗽、腹泻、肺炎等常见病,以及儿童保健");

    private int seedDepartment() {
        // 拼"机构名 - 科室":先建 institutionId→name 映射,避免 N+1。
        Map<Long, String> instNames = new HashMap<>();
        for (MedicalInstitution i : medicalInstitutionMapper.selectList(null)) {
            instNames.put(i.getId(), i.getName());
        }
        int n = 0;
        for (Department d : departmentMapper.selectList(null)) {
            String inst = instNames.getOrDefault(d.getInstitutionId(), "");
            // 诊疗范围按科室名匹配补充(名字为空/未知/脏数据时 fields 自动跳过该字段,不破坏原文)
            String text = fields("机构", inst, "科室", d.getName())
                    + "\n" + fields("诊疗范围", DEPT_SCOPE.get(d.getName() == null ? "" : d.getName().trim()));
            String scope = d.getInstitutionId() != null ? "INSTITUTION:" + d.getInstitutionId() : "GLOBAL";
            ingest("department", "科室-" + inst + "-" + nullToEmpty(d.getName()), text, scope, id(d));
            n++;
        }
        return n;
    }

    private int seedSalesLocation() {
        // 城市 cityId → "省+市"(如"湖南长沙"),让"在湖南/长沙去哪买药"这类按地域的提问能命中;
        // 公司 companyId → 药企名,补"所属药企"。两份数据量都小,一次性建 Map 避免 N+1。
        Map<Long, String> cityLabel = new HashMap<>();
        for (City c : cityMapper.selectList(null)) {
            cityLabel.put(c.getId(), join("", c.getProvince(), c.getName()));
        }
        Map<Long, String> companyNames = new HashMap<>();
        for (PharmaCompany c : pharmaCompanyMapper.selectList(null)) {
            companyNames.put(c.getId(), c.getName());
        }
        int n = 0;
        for (SalesLocation s : salesLocationMapper.selectList(null)) {
            String city = cityLabel.getOrDefault(s.getCityId(), "");
            String company = s.getCompanyId() == null ? "" : companyNames.getOrDefault(s.getCompanyId(), "");
            String coords = (s.getLongitude() != null && s.getLatitude() != null)
                    ? s.getLongitude().toPlainString() + "," + s.getLatitude().toPlainString() : "";
            // 标签式字段(非"·"无标签拼接):避免 LLM 把"销售网点:湘江店 · 周口店"这类字段分隔误读成两个网点
            String text = fields(
                    "销售网点", s.getName(),
                    "城市", city,
                    "所属药企", company,
                    "地址", s.getAddress(),
                    "经纬度", coords,
                    "联系人", s.getContactPerson(),
                    "电话", s.getContactPhone());
            String scope = s.getCompanyId() != null ? "COMPANY:" + s.getCompanyId() : "GLOBAL";
            ingest("sales_location", "网点-" + nullToEmpty(s.getName()), text, scope, id(s));
            n++;
        }
        return n;
    }

    // ---- 辅助 ----

    /** 单条入库:复用 KnowledgeService.ingest(切块+嵌入+去重+落库)。sourceRef=业务主键便于溯源。 */
    private void ingest(String sourceType, String title, String text, String scope, String sourceRef) {
        KbIngestDTO dto = new KbIngestDTO();
        dto.setTitle(title);
        dto.setText(text);
        dto.setSourceType(sourceType);
        dto.setSourceRef(sourceRef);
        dto.setScope(scope);
        knowledgeService.ingest(dto, SYSTEM_USER);
    }

    private static int tally(String key, Map<String, Long> byType, int n) {
        byType.put(key, (long) n);
        return n;
    }

    private static String policyLabel(Integer t) {
        if (t == null) return "政策";
        return switch (t) {
            case 1 -> "医保政策";
            case 2 -> "药企公告";
            case 3 -> "价格政策";
            default -> "政策";
        };
    }

    /** 用分隔符拼接非空片段。 */
    private static String join(String sep, String... parts) {
        StringJoiner sj = new StringJoiner(sep);
        for (String p : parts) {
            if (p != null && !p.isBlank()) sj.add(p);
        }
        return sj.toString();
    }

    /** 标签式拼字段("标签:值" 以 " | " 连,空值跳过):比无标签的 · 拼接更不易被 LLM 误读成多个实体(治"一条数据当两个答案")。 */
    private static String fields(String... kv) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            String v = kv[i + 1];
            if (v == null || v.isBlank()) continue;
            if (sb.length() > 0) sb.append(" | ");
            sb.append(kv[i]).append(':').append(v.trim());
        }
        return sb.toString();
    }

    private static boolean isBlank(String s) { return s == null || s.isBlank(); }
    private static String nullToEmpty(String s) { return s == null ? "" : s; }
    private static String id(BaseEntity e) { return e.getId() == null ? "" : String.valueOf(e.getId()); }
}
