package com.ke.bella.openapi.service;

import com.alicp.jetcache.CacheManager;
import com.alicp.jetcache.anno.CacheInvalidate;
import com.alicp.jetcache.anno.CachePenetrationProtect;
import com.alicp.jetcache.anno.CacheType;
import com.alicp.jetcache.anno.CacheUpdate;
import com.alicp.jetcache.anno.Cached;
import com.alicp.jetcache.template.QuickConfig;
import com.ke.bella.openapi.BellaContext;
import com.ke.bella.openapi.EndpointContext;
import com.ke.bella.openapi.Operator;
import com.ke.bella.openapi.PermissionCondition;
import com.ke.bella.openapi.apikey.AkOperation;
import com.ke.bella.openapi.apikey.ApikeyChangeLog;
import com.ke.bella.openapi.apikey.ApikeyCreateOp;
import com.ke.bella.openapi.apikey.ApikeyInfo;
import com.ke.bella.openapi.apikey.ApikeyBrief;
import com.ke.bella.openapi.apikey.ApikeyOps;
import com.ke.bella.openapi.apikey.ApikeyTransferLog;
import com.ke.bella.openapi.apikey.SubApikeyUpdateOp;
import com.ke.bella.openapi.apikey.TransferApikeyOwnerOp;
import com.ke.bella.openapi.billing.BillingOps;
import com.ke.bella.openapi.common.EntityConstants;
import com.ke.bella.openapi.common.exception.BellaException;
import com.ke.bella.openapi.common.exception.BizParamCheckException;
import com.ke.bella.openapi.event.ApiKeyChangeEvent;
import com.ke.bella.openapi.event.ApiKeyTransferEvent;
import com.ke.bella.openapi.db.repo.ApikeyChangeLogRepo;
import com.ke.bella.openapi.db.repo.ApikeyCostRepo;
import com.ke.bella.openapi.db.repo.ApikeyRepo;
import com.ke.bella.openapi.db.repo.ApikeyRoleRepo;
import com.ke.bella.openapi.db.repo.ApikeyTransferLogRepo;
import com.ke.bella.openapi.db.repo.UserRepo;
import com.ke.bella.openapi.db.repo.Page;
import com.ke.bella.openapi.safety.ISafetyAuditService;
import com.ke.bella.openapi.protocol.limiter.QpsLimiterManager;
import com.ke.bella.openapi.tables.pojos.ApikeyDB;
import com.ke.bella.openapi.tables.pojos.ApikeyMonthCostDB;
import com.ke.bella.openapi.tables.pojos.ApikeyRoleDB;
import com.ke.bella.openapi.tables.pojos.UserDB;
import com.ke.bella.openapi.utils.EncryptUtils;
import com.ke.bella.openapi.utils.JacksonUtils;
import com.ke.bella.openapi.utils.MatchUtils;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.Assert;

import javax.annotation.PostConstruct;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static com.ke.bella.openapi.common.EntityConstants.ACTIVE;
import static com.ke.bella.openapi.common.EntityConstants.CONSOLE;
import static com.ke.bella.openapi.common.EntityConstants.INACTIVE;
import static com.ke.bella.openapi.common.EntityConstants.ORG;
import static com.ke.bella.openapi.common.EntityConstants.PERSON;
import static com.ke.bella.openapi.common.EntityConstants.PROJECT;
import static com.ke.bella.openapi.common.EntityConstants.SYSTEM;

@Slf4j
@Component
public class ApikeyService {
    @Autowired
    private ApikeyRepo apikeyRepo;

    @Autowired
    private ApikeyRoleRepo apikeyRoleRepo;

    @Autowired
    private ApikeyCostRepo apikeyCostRepo;

    @Autowired
    private ApikeyTransferLogRepo apikeyTransferLogRepo;

    @Autowired
    private ApikeyChangeLogRepo apikeyChangeLogRepo;

    @Autowired
    private UserRepo userRepo;

    @Value("${apikey.basic.monthQuota:200}")
    private int basicMonthQuota;

    @Value("${apikey.basic.roleCode:low}")
    private String basicRoleCode;

    @Value("${apikey.basic.safetyLevel:40}")
    private byte basicSafetyLevel;

    @Value("#{'${apikey.basic.childRoleCodes:low,high}'.split (',')}")
    private List<String> childRoleCodes;

    @Value("${apikey.personal.parentLimit:10}")
    private int personalParentLimit;

    @Value("${cache.use:true}")
    private boolean useCache;
    @Autowired
    private CacheManager cacheManager;
    @Autowired
    private ApplicationContext applicationContext;
    @Autowired
    private ApplicationEventPublisher eventPublisher;
    @Autowired
    private ISafetyAuditService safetyAuditService;
    @Autowired
    private AkPermissionChecker akPermissionChecker;
    @Autowired
    private QpsLimiterManager qpsLimiterManager;
    private static final String apikeyCacheKey = "apikey:sha:";
    private static final int MAX_QPS_LIMIT = 200;

    @PostConstruct
    public void postConstruct() {
        QuickConfig quickConfig = QuickConfig.newBuilder(apikeyCacheKey)
                .cacheNullValue(true)
                .cacheType(CacheType.LOCAL)
                .expire(Duration.ofSeconds(30))
                .localExpire(Duration.ofSeconds(30))
                .localLimit(500)
                .penetrationProtect(true)
                .penetrationProtectTimeout(Duration.ofSeconds(10))
                .build();
        cacheManager.getOrCreateCache(quickConfig);
    }

    @Transactional
    public String apply(ApikeyOps.ApplyOp op) {
        if(PERSON.equals(op.getOwnerType())) {
            return applyForPerson(op);
        }
        return applyForNonPerson(op);
    }

    @Transactional
    public String applyForPerson(ApikeyOps.ApplyOp op) {
        Assert.isTrue(PERSON.equals(op.getOwnerType()), "ownerType必须为person");
        // 若传入 ownerUserId，通过 userId 查用户并按 source 规则计算 ownerCode（规则同 updateManager，见注释）
        if(op.getOwnerUserId() != null) {
            UserDB ownerUser = userRepo.queryById(op.getOwnerUserId());
            Assert.notNull(ownerUser, "所有者用户不存在");
            String ownerCode = resolveUserCode(BellaContext.getOperator(), ownerUser);
            op.setOwnerCode(ownerCode);
            op.setOwnerName(ownerUser.getUserName());
        }
        if(StringUtils.isNotEmpty(op.getRoleCode())) {
            Assert.isTrue(childRoleCodes.contains(op.getRoleCode()), "role code不可使用");
        }
        int activeParentCount = apikeyRepo.countActivePersonalParents(op.getOwnerCode());
        if(activeParentCount >= personalParentLimit) {
            throw new BizParamCheckException(String.format("个人父AK数量上限为%d个", personalParentLimit));
        }
        String ak = UUID.randomUUID().toString();
        ApikeyDB db = buildApikeyDB(ak, op);
        // person 类型：若未指定管理人，默认为 owner 本人
        if(StringUtils.isNotEmpty(op.getManagerCode())) {
            db.setManagerCode(op.getManagerCode());
            db.setManagerName(op.getManagerName());
        } else {
            db.setManagerCode(op.getOwnerCode());
            db.setManagerName(op.getOwnerName());
        }
        apikeyRepo.insert(db);
        return ak;
    }

    @Transactional
    public String applyForNonPerson(ApikeyOps.ApplyOp op) {
        Assert.isTrue(!PERSON.equals(op.getOwnerType()), "ownerType不可为person");
        // 仅管理员（console/all）或 SYSTEM 类型 AK 可创建非个人 AK
        Assert.isTrue(akPermissionChecker.hasAdminPermission(), "无权创建非个人类型AK");
        if(StringUtils.isNotEmpty(op.getRoleCode())) {
            Assert.isTrue(childRoleCodes.contains(op.getRoleCode()), "role code不可使用");
        }
        String ak = UUID.randomUUID().toString();
        ApikeyDB db = buildApikeyDB(ak, op);
        // 若未指定管理人，默认为创建人
        if(StringUtils.isNotEmpty(op.getManagerCode())) {
            db.setManagerCode(op.getManagerCode());
            db.setManagerName(op.getManagerName());
        } else {
            Operator creator = BellaContext.getOperator();
            db.setManagerCode(creator.getUserId().toString());
            db.setManagerName(creator.getUserName());
        }
        apikeyRepo.insert(db);
        return ak;
    }

    private ApikeyDB buildApikeyDB(String ak, ApikeyOps.ApplyOp op) {
        String sha = EncryptUtils.sha256(ak);
        String display = EncryptUtils.desensitize(ak);
        ApikeyDB db = new ApikeyDB();
        db.setAkSha(sha);
        db.setAkDisplay(display);
        db.setOwnerType(op.getOwnerType());
        db.setOwnerCode(op.getOwnerCode());
        db.setOwnerName(op.getOwnerName());
        db.setRoleCode(StringUtils.isEmpty(op.getRoleCode()) ? basicRoleCode : op.getRoleCode());
        db.setSafetyLevel(basicSafetyLevel);
        db.setMonthQuota(op.getMonthQuota() == null ? BigDecimal.valueOf(basicMonthQuota) : op.getMonthQuota());
        db.setQpsLimit(qpsLimiterManager.getDefaultLimit());
        db.setName(op.getName());
        db.setRemark(op.getRemark());
        return db;
    }

    @Transactional
    public String createByParentCode(ApikeyCreateOp op) {
        ApikeyInfo apikey = queryByCode(op.getParentCode(), true);
        Assert.notNull(apikey, "父AK不存在或已停用");
        checkPermission(op.getParentCode(), AkOperation.CREATE_CHILD);
        Assert.isTrue(StringUtils.isEmpty(apikey.getParentCode()), "当前AK无创建子AK权限");
        if(StringUtils.isNotEmpty(op.getRoleCode())) {
            apikeyRoleRepo.checkExist(op.getRoleCode(), true);
        }
        Assert.isTrue(op.getMonthQuota() == null || op.getMonthQuota().doubleValue() <= apikey.getMonthQuota().doubleValue(), "配额超出ak的最大配额");
        Assert.isTrue(op.getSafetyLevel() <= apikey.getSafetyLevel(), "安全等级超出ak的最高等级");
        String ak = UUID.randomUUID().toString();
        String sha = EncryptUtils.sha256(ak);
        String display = EncryptUtils.desensitize(ak);
        ApikeyDB db = new ApikeyDB();
        db.setAkSha(sha);
        db.setAkDisplay(display);
        db.setParentCode(op.getParentCode());
        db.setOutEntityCode(op.getOutEntityCode());
        db.setOwnerType(apikey.getOwnerType());
        db.setOwnerCode(apikey.getOwnerCode());
        db.setOwnerName(apikey.getOwnerName());
        db.setManagerCode(StringUtils.defaultString(apikey.getManagerCode(), ""));
        db.setManagerName(StringUtils.defaultString(apikey.getManagerName(), ""));
        db.setRoleCode(op.getRoleCode());
        db.setMonthQuota(op.getMonthQuota());
        db.setQpsLimit(qpsLimiterManager.getDefaultLimit());
        db.setSafetyLevel(op.getSafetyLevel());
        db.setName(op.getName());
        db.setRemark(op.getRemark());
        db = apikeyRepo.insert(db);
        if(CollectionUtils.isNotEmpty(op.getPaths())) {
            boolean match = op.getPaths().stream()
                    .allMatch(url -> apikey.getRolePath().getIncluded().stream().anyMatch(pattern -> MatchUtils.matchUrl(pattern, url))
                            && apikey.getRolePath().getExcluded().stream().noneMatch(pattern -> MatchUtils.matchUrl(pattern, url)));
            Assert.isTrue(match, "超出ak的权限范围");
            updateRole(ApikeyOps.RoleOp.builder().code(db.getCode()).paths(op.getPaths()).build());
        }
        return ak;
    }

    @Transactional
    public boolean updateSubApikey(SubApikeyUpdateOp op) {
        ApikeyInfo target = apikeyRepo.queryByCode(op.getCode());
        Assert.notNull(target, "ak不存在");
        boolean topLevel = StringUtils.isBlank(target.getParentCode());
        if(topLevel) {
            Assert.isTrue(op.getName() == null && op.getOutEntityCode() == null && op.getRoleCode() == null
                    && op.getMonthQuota() == null && op.getSafetyLevel() == null && CollectionUtils.isEmpty(op.getPaths()),
                    "顶层ak仅支持修改备注");
        }
        ApikeyInfo apikey = topLevel ? target : queryByCode(target.getParentCode(), false);
        Assert.notNull(apikey, "父ak不存在");
        checkPermission(target.getCode(), AkOperation.CREATE_CHILD);
        if(op.getRoleCode() != null) {
            apikeyRoleRepo.checkExist(op.getRoleCode(), true);
        }
        if(op.getMonthQuota() != null) {
            Assert.isTrue(op.getMonthQuota().compareTo(BigDecimal.ZERO) > 0, "配额应大于0");
            Assert.isTrue(op.getMonthQuota().compareTo(apikey.getMonthQuota()) <= 0, "配额超出ak的最大配额");
        }
        if(op.getSafetyLevel() != null) {
            Assert.isTrue(op.getSafetyLevel() <= apikey.getSafetyLevel(), "安全等级超出ak的最高等级");
        }
        apikeyRepo.updateSubApikeyFields(op);
        if(CollectionUtils.isNotEmpty(op.getPaths())) {
            boolean match = op.getPaths().stream()
                    .allMatch(url -> apikey.getRolePath().getIncluded().stream().anyMatch(pattern -> MatchUtils.matchUrl(pattern, url))
                            && apikey.getRolePath().getExcluded().stream().noneMatch(pattern -> MatchUtils.matchUrl(pattern, url)));
            Assert.isTrue(match, "超出ak的权限范围");
            updateRole(ApikeyOps.RoleOp.builder().code(op.getCode()).paths(op.getPaths()).build());
        }
        return true;
    }

    @Transactional
    public String reset(ApikeyOps.CodeOp op) {
        apikeyRepo.checkExist(op.getCode(), true);
        checkPermission(op.getCode(), AkOperation.RESET);
        String ak = UUID.randomUUID().toString();
        String sha = EncryptUtils.sha256(ak);
        String display = EncryptUtils.desensitize(ak);
        ApikeyDB db = new ApikeyDB();
        db.setAkSha(sha);
        db.setAkDisplay(display);
        apikeyRepo.update(db, op.getCode());
        return ak;
    }

    @Transactional
    public void rename(ApikeyOps.NameOp op) {
        checkPermission(op.getCode(), AkOperation.RENAME);
        apikeyRepo.update(op, op.getCode());
    }

    @Transactional
    public void bindService(ApikeyOps.ServiceOp op) {
        checkPermission(op.getCode(), AkOperation.BIND_SERVICE);
        apikeyRepo.update(op, op.getCode());
    }

    @Transactional
    public void updateRole(ApikeyOps.RoleOp op) {
        apikeyRepo.checkExist(op.getCode(), true);
        checkPermission(op.getCode(), AkOperation.UPDATE_ROLE);
        if(StringUtils.isNotEmpty(op.getRoleCode())) {
            apikeyRoleRepo.checkExist(op.getRoleCode(), true);
        } else {
            ApikeyRoleDB roleDB = new ApikeyRoleDB();
            ApikeyInfo.RolePath rolePath = new ApikeyInfo.RolePath();
            rolePath.setIncluded(op.getPaths());
            roleDB.setPath(JacksonUtils.serialize(rolePath));
            roleDB = apikeyRoleRepo.insert(roleDB);
            op.setRoleCode(roleDB.getRoleCode());
        }
        apikeyRepo.update(op, op.getCode());
    }

    @Transactional
    public void certify(ApikeyOps.CertifyOp op) {
        apikeyRepo.checkExist(op.getCode(), true);
        checkPermission(op.getCode(), AkOperation.CERTIFY);
        Byte level = safetyAuditService.fetchLevelByCertifyCode(op.getCertifyCode());
        ApikeyDB db = new ApikeyDB();
        db.setCertifyCode(op.getCertifyCode());
        db.setSafetyLevel(level);
        apikeyRepo.update(db, op.getCode());
    }

    @Transactional
    public void updateQuota(ApikeyOps.QuotaOp op) {
        apikeyRepo.checkExist(op.getCode(), true);
        checkPermission(op.getCode(), AkOperation.UPDATE_QUOTA);
        apikeyRepo.update(op, op.getCode());
    }

    @Transactional
    public void updateQpsLimit(ApikeyOps.QpsLimitOp op) {
        Assert.notNull(op.getQpsLimit(), "QPS限流大小不可为空");
        Assert.isTrue(op.getQpsLimit() >= 0 && op.getQpsLimit() <= MAX_QPS_LIMIT, "QPS限流大小必须在0-200之间");
        ApikeyDB existing = apikeyRepo.queryByUniqueKey(op.getCode());
        Assert.notNull(existing, "AK不存在");
        akPermissionChecker.check(existing, AkOperation.UPDATE_QPS);
        apikeyRepo.update(op, op.getCode());
        eventPublisher.publishEvent(new ApiKeyChangeEvent(Collections.singletonList(op.getCode())));
    }

    @Transactional
    public void changeStatus(ApikeyOps.CodeOp op, boolean active) {
        apikeyRepo.checkExist(op.getCode(), true);
        checkPermission(op.getCode(), AkOperation.CHANGE_STATUS);
        String status = active ? ACTIVE : INACTIVE;
        apikeyRepo.updateStatus(op.getCode(), status);
    }

    public ApikeyInfo verifyAuth(String auth) {
        String ak;
        if(auth.startsWith("Bearer ")) {
            ak = auth.substring(7);
        } else {
            ak = auth;
        }
        String sha = EncryptUtils.sha256(ak);
        ApikeyInfo info = queryBySha(sha, true);
        if(info == null) {
            String display = EncryptUtils.desensitizeByLength(auth);
            String displayAk = EncryptUtils.desensitize(ak);
            throw new BellaException.AuthorizationException("api key不存在，请求的header为：" + display + ", apikey为：" + displayAk);
        }
        if(StringUtils.isNotEmpty(info.getParentCode())) {
            ApikeyInfo parent = queryByCode(info.getParentCode(), true);
            if(parent == null) {
                String display = EncryptUtils.desensitizeByLength(auth);
                String displayAk = EncryptUtils.desensitize(ak);
                throw new BellaException.AuthorizationException("api key不存在，请求的header为：" + display + ", apikey为：" + displayAk);
            }
            info.setParentInfo(parent);
        }
        info.setApikey(ak);
        return info;
    }

    public ApikeyInfo verifyAuthByCode(String code) {
        ApikeyInfo info = queryByCode(code, true);
        if(info == null) {
            throw new BellaException.AuthorizationException("api key不存在");
        }
        if(StringUtils.isNotEmpty(info.getParentCode())) {
            ApikeyInfo parent = queryByCode(info.getParentCode(), true);
            if(parent == null) {
                throw new BellaException.AuthorizationException("api key不存在");
            }
            info.setParentInfo(parent);
        }
        if(PERSON.equals(info.getOwnerType())) {
            info.setUserId(Long.parseLong(info.getOwnerCode()));
        } else {
            info.setUserId(0L);
        }
        return info;
    }

    public ApikeyInfo queryBySha(String sha, boolean onlyActive) {
        ApikeyInfo apikeyInfo;
        if(useCache && onlyActive) {
            apikeyInfo = applicationContext.getBean(ApikeyService.class).queryWithCache(sha);
        } else {
            apikeyInfo = apikeyRepo.queryBySha(sha);
        }
        if(apikeyInfo != null) {
            if(apikeyInfo.getOwnerType().equals(PERSON)) {
                apikeyInfo.setUserId(Long.parseLong(apikeyInfo.getOwnerCode()));
            } else {
                apikeyInfo.setUserId(0L);
            }
        }
        return apikeyInfo;
    }

    public ApikeyInfo queryByCode(String code, boolean onlyActive) {
        ApikeyInfo apikeyInfo = apikeyRepo.queryByCode(code);
        if(apikeyInfo == null || (onlyActive && apikeyInfo.getStatus().equals(INACTIVE))) {
            return null;
        }
        return apikeyInfo;
    }

    public ApikeyInfo queryByCodeWithPermission(String code, boolean onlyActive) {
        ApikeyInfo apikeyInfo = queryByCode(code, onlyActive);
        if(apikeyInfo != null) {
            akPermissionChecker.check(apikeyInfo, AkOperation.QUERY);
        }
        return apikeyInfo;
    }

    public ApikeyBrief queryParentQuotaInfoForChild(String childCode) {
        ApikeyInfo child = queryByCode(childCode, true);
        if(child == null) {
            throw new BellaException.AuthorizationException("没有操作权限");
        }
        akPermissionChecker.check(child, AkOperation.QUERY);
        Assert.hasText(child.getParentCode(), "只支持查询子AK的父AK信息");

        ApikeyInfo parent = queryByCode(child.getParentCode(), true);
        Assert.notNull(parent, "父AK不存在或已停用");
        ApikeyBrief brief = new ApikeyBrief();
        brief.setCode(parent.getCode());
        brief.setName(parent.getName());
        brief.setOwnerType(parent.getOwnerType());
        brief.setManagerCode(parent.getManagerCode());
        brief.setManagerName(parent.getManagerName());
        return brief;
    }

    @Transactional
    @CacheUpdate(name = "apikey:cost:month:", key = "#akCode + ':' + #month", value = "#result")
    public BigDecimal recordCost(String akCode, String month, BigDecimal cost) {
        BigDecimal amount = apikeyCostRepo.queryCost(akCode, month);
        if(amount == null) {
            apikeyCostRepo.insert(akCode, month);
        }
        apikeyCostRepo.increment(akCode, month, cost);
        return apikeyCostRepo.queryCost(akCode, month);
    }

    @Cached(name = "apikey:cost:month:", key = "#akCode + ':' + #month", expire = 31 * 24
            * 3600, condition = "T(com.ke.bella.openapi.utils.DateTimeUtils).isCurrentMonth(#month)")
    @CachePenetrationProtect(timeout = 5)
    public BigDecimal loadCost(String akCode, String month) {
        BigDecimal amount = apikeyCostRepo.queryCost(akCode, month);
        return amount == null ? BigDecimal.ZERO : amount;
    }

    public List<ApikeyMonthCostDB> queryBillingsByAkCode(String akCode) {
        return apikeyCostRepo.queryByAkCode(akCode);
    }

    public List<BillingOps.BillingAkOption> listBillingQueryableAkOptions() {
        List<ApikeyDB> directAks = listBillingDirectAks();
        if(CollectionUtils.isEmpty(directAks)) {
            return Collections.emptyList();
        }
        List<ApikeyDB> queryableAks = listBillingQueryableAks(directAks);
        Set<String> directCodes = directAks.stream().map(ApikeyDB::getCode).collect(Collectors.toSet());
        return buildBillingAkOptionTree(queryableAks, directCodes);
    }

    private List<BillingOps.BillingAkOption> buildBillingAkOptionTree(List<ApikeyDB> queryableAks, Set<String> directCodes) {
        Map<String, BillingOps.BillingAkOption> optionMap = new LinkedHashMap<>();
        for(ApikeyDB ak : queryableAks) {
            optionMap.put(ak.getCode(), buildBillingAkOption(ak, directCodes.contains(ak.getCode())));
        }
        Set<String> missingParentCodes = queryableAks.stream()
                .map(ApikeyDB::getParentCode)
                .filter(parentCode -> StringUtils.isNotEmpty(parentCode) && !optionMap.containsKey(parentCode))
                .collect(Collectors.toSet());
        if(CollectionUtils.isNotEmpty(missingParentCodes)) {
            apikeyRepo.listActiveByCodes(missingParentCodes)
                    .forEach(parent -> optionMap.put(parent.getCode(), buildBillingAkOption(parent, false)));
        }

        List<BillingOps.BillingAkOption> roots = new ArrayList<>();
        for(BillingOps.BillingAkOption option : optionMap.values()) {
            BillingOps.BillingAkOption parent = StringUtils.isEmpty(option.getParentCode()) ? null : optionMap.get(option.getParentCode());
            if(parent == null) {
                roots.add(option);
            } else {
                parent.getChildren().add(option);
                parent.setHasChildren(true);
            }
        }
        return roots;
    }

    public Set<String> resolveBillingQueryableAkCodes() {
        List<ApikeyDB> directAks = listBillingDirectAks();
        if(CollectionUtils.isEmpty(directAks)) {
            return Collections.emptySet();
        }
        return listBillingQueryableAks(directAks).stream()
                .map(ApikeyDB::getCode)
                .collect(Collectors.toCollection(java.util.LinkedHashSet::new));
    }

    private List<ApikeyDB> listBillingQueryableAks(List<ApikeyDB> directAks) {
        Set<String> parentCodes = directAks.stream()
                .filter(ak -> StringUtils.isEmpty(ak.getParentCode()))
                .map(ApikeyDB::getCode)
                .collect(Collectors.toSet());
        List<ApikeyDB> children = CollectionUtils.isEmpty(parentCodes) ? Collections.emptyList() : apikeyRepo.listActiveChildrenByParentCodes(parentCodes);
        Map<String, ApikeyDB> merged = new LinkedHashMap<>();
        directAks.forEach(ak -> merged.put(ak.getCode(), ak));
        children.forEach(ak -> merged.put(ak.getCode(), ak));
        return new ArrayList<>(merged.values());
    }

    private List<ApikeyDB> listBillingDirectAks() {
        String userCode = resolveCurrentUserCode();
        return apikeyRepo.listBillingDirectAccessKeys(userCode);
    }

    private String resolveCurrentUserCode() {
        Operator currentOperator = BellaContext.getOperator();
        UserDB currentUser = userRepo.queryById(currentOperator.getUserId());
        if(currentUser == null) {
            return currentOperator.getUserId().toString();
        }
        return resolveUserCode(currentOperator, currentUser);
    }

    private BillingOps.BillingAkOption buildBillingAkOption(ApikeyDB ak, boolean directPermission) {
        return BillingOps.BillingAkOption.builder()
                .code(ak.getCode())
                .name(ak.getName())
                .akDisplay(ak.getAkDisplay())
                .ownerType(ak.getOwnerType())
                .ownerName(ak.getOwnerName())
                .parentCode(ak.getParentCode())
                .directPermission(directPermission)
                .build();
    }

    @Transactional
    public ApikeyOps.ChangeResult changeOwner(ApikeyOps.ChangeOwnerOp op) {
        Assert.isTrue(PERSON.equals(op.getTargetOwnerType()) || ORG.equals(op.getTargetOwnerType()) || PROJECT.equals(op.getTargetOwnerType()),
                "targetOwnerType仅支持person、org或project");

        ApikeyInfo source = apikeyRepo.queryByCode(op.getCode());
        Assert.notNull(source, "AK不存在");
        Assert.isTrue(ACTIVE.equals(source.getStatus()), "AK状态不允许变更");
        akPermissionChecker.check(source, AkOperation.CHANGE_OWNER);

        String targetOwnerCode = StringUtils.defaultIfEmpty(op.getTargetOwnerCode(), source.getOwnerCode());
        String targetOwnerName = StringUtils.defaultIfEmpty(op.getTargetOwnerName(), source.getOwnerName());
        boolean changed = !StringUtils.equals(op.getTargetOwnerType(), source.getOwnerType())
                || !StringUtils.equals(targetOwnerCode, source.getOwnerCode())
                || !StringUtils.equals(targetOwnerName, source.getOwnerName());
        Assert.isTrue(changed, "未检测到有效变更");

        List<String> affectedCodes = Collections.singletonList(op.getCode());

        ApikeyDB updateDB = new ApikeyDB();
        updateDB.setOwnerType(op.getTargetOwnerType());
        updateDB.setOwnerCode(targetOwnerCode);
        updateDB.setOwnerName(targetOwnerName);
        updateDB.setMuid(BellaContext.getOperator().getUserId());
        updateDB.setMuName(BellaContext.getOperator().getUserName());

        apikeyRepo.update(updateDB, op.getCode());

        Operator currentOperator = BellaContext.getOperator();
        apikeyChangeLogRepo.insertOwnerChangeLog(op, source, affectedCodes, targetOwnerCode, targetOwnerName, currentOperator);
        eventPublisher.publishEvent(new ApiKeyChangeEvent(affectedCodes));

        return ApikeyOps.ChangeResult.builder()
                .code(op.getCode())
                .action("owner_change")
                .affectedCount(affectedCodes.size())
                .build();
    }

    @Transactional
    public ApikeyOps.ChangeResult changeParent(ApikeyOps.ChangeParentOp op) {
        ApikeyInfo source = apikeyRepo.queryByCode(op.getCode());
        Assert.notNull(source, "源AK不存在");
        Assert.isTrue(ACTIVE.equals(source.getStatus()), "源AK状态不允许变更");
        akPermissionChecker.check(source, AkOperation.CHANGE_PARENT);

        ApikeyInfo targetParent = apikeyRepo.queryByCode(op.getTargetParentCode());
        Assert.notNull(targetParent, "目标父AK不存在");
        Assert.isTrue(ACTIVE.equals(targetParent.getStatus()), "目标父AK状态不允许挂靠");
        Assert.isTrue(StringUtils.isEmpty(targetParent.getParentCode()), "目标AK必须是父级AK");
        Assert.isTrue(!StringUtils.equals(source.getCode(), targetParent.getCode()), "源AK与目标父AK不可相同");
        Assert.isTrue(!StringUtils.equals(source.getParentCode(), op.getTargetParentCode()), "源AK已挂在该目标父AK下");
        akPermissionChecker.check(targetParent, AkOperation.CREATE_CHILD);

        List<ApikeyDB> children = StringUtils.isEmpty(source.getParentCode()) ? listChildren(op.getCode()) : new ArrayList<>();
        List<String> affectedCodes = collectAffectedCodes(op.getCode(), children);
        Operator currentOperator = BellaContext.getOperator();

        apikeyRepo.updateParentByCode(op.getCode(), op.getTargetParentCode(), currentOperator.getUserId(), currentOperator.getUserName());
        if(StringUtils.isEmpty(source.getParentCode())) {
            apikeyRepo.batchUpdateParentByParentCode(op.getCode(), op.getTargetParentCode(), currentOperator.getUserId(),
                    currentOperator.getUserName());
        }

        apikeyChangeLogRepo.insertParentChangeLog(op, source, affectedCodes, currentOperator);
        eventPublisher.publishEvent(new ApiKeyChangeEvent(affectedCodes));

        return ApikeyOps.ChangeResult.builder()
                .code(op.getCode())
                .action("parent_change")
                .affectedCount(affectedCodes.size())
                .build();
    }

    public ApikeyOps.OwnerInheritancePreview previewOwnerInheritance(ApikeyOps.OwnerInheritanceOp op) {
        ApikeyInfo parent = validateOwnerInheritanceParent(op);
        List<ApikeyDB> mismatchedChildren = listOwnerMismatchedChildren(parent);
        List<ApikeyOps.OwnerInheritanceItem> items = new ArrayList<>();
        for(ApikeyDB child : mismatchedChildren) {
            items.add(buildOwnerInheritanceItem(parent, child));
        }
        return ApikeyOps.OwnerInheritancePreview.builder()
                .parentCode(parent.getCode())
                .parentOwnerType(parent.getOwnerType())
                .parentOwnerCode(parent.getOwnerCode())
                .parentOwnerName(parent.getOwnerName())
                .mismatchedCount(items.size())
                .items(items)
                .build();
    }

    private ApikeyInfo validateOwnerInheritanceParent(ApikeyOps.OwnerInheritanceOp op) {
        ApikeyInfo parent = apikeyRepo.queryByCode(op.getParentCode());
        Assert.notNull(parent, "父AK不存在");
        Assert.isTrue(ACTIVE.equals(parent.getStatus()), "父AK状态不允许检查");
        Assert.isTrue(StringUtils.isEmpty(parent.getParentCode()), "只能检查父级AK的直属子AK归属");
        if(!akPermissionChecker.hasAdminPermission()) {
            akPermissionChecker.check(parent, AkOperation.CREATE_CHILD);
        }
        return parent;
    }

    private List<ApikeyDB> listOwnerMismatchedChildren(ApikeyInfo parent) {
        List<ApikeyDB> children = listChildren(parent.getCode());
        List<ApikeyDB> mismatchedChildren = new ArrayList<>();
        for(ApikeyDB child : children) {
            if(!StringUtils.equals(parent.getOwnerType(), child.getOwnerType())
                    || !StringUtils.equals(parent.getOwnerCode(), child.getOwnerCode())
                    || !StringUtils.equals(parent.getOwnerName(), child.getOwnerName())) {
                mismatchedChildren.add(child);
            }
        }
        return mismatchedChildren;
    }

    private ApikeyOps.OwnerInheritanceItem buildOwnerInheritanceItem(ApikeyInfo parent, ApikeyDB child) {
        return ApikeyOps.OwnerInheritanceItem.builder()
                .code(child.getCode())
                .akDisplay(child.getAkDisplay())
                .name(child.getName())
                .currentOwnerType(child.getOwnerType())
                .currentOwnerCode(child.getOwnerCode())
                .currentOwnerName(child.getOwnerName())
                .targetOwnerType(parent.getOwnerType())
                .targetOwnerCode(parent.getOwnerCode())
                .targetOwnerName(parent.getOwnerName())
                .managerCode(child.getManagerCode())
                .managerName(child.getManagerName())
                .build();
    }

    @Transactional
    public void updateManager(ApikeyOps.ManagerOp op) {
        ApikeyDB existing = apikeyRepo.queryByUniqueKey(op.getCode());
        Assert.notNull(existing, "AK不存在");
        akPermissionChecker.check(existing, AkOperation.UPDATE_MANAGER);
        ApikeyDB db = new ApikeyDB();
        // 若传入 managerUserId，通过 userId 查用户并按 source 规则计算 managerCode。
        // 【注意】owner_code / manager_code 存储的身份标识存在双轨制：
        //   - CAS 场景（企业内网）：sourceId == userId.toString()，存的是 ucid（即 sourceId）
        //   - OAuth 场景（GitHub/Google）：sourceId 是外部平台 id，userId 是数据库自增 id（>=10000000），存的是 userId
        // 判断依据：若当前操作者的 sourceId == userId.toString()，说明处于 CAS 场景，目标用户存 sourceId；否则存 userId。
        // TODO: 后续应统一规范为只存 sourceId，消除双轨制，届期需做历史数据迁移。
        if(op.getManagerUserId() != null) {
            UserDB managerUser = userRepo.queryById(op.getManagerUserId());
            Assert.notNull(managerUser, "管理人用户不存在");
            String managerCode = resolveUserCode(BellaContext.getOperator(), managerUser);
            db.setManagerCode(managerCode);
            db.setManagerName(StringUtils.defaultIfEmpty(managerUser.getUserName(), "用户" + managerUser.getId()));
        } else {
            db.setManagerCode(StringUtils.defaultString(op.getManagerCode(), ""));
            db.setManagerName(StringUtils.defaultString(op.getManagerName(), ""));
        }
        apikeyRepo.fillUpdatorInfo(db);
        apikeyRepo.update(db, op.getCode());
        boolean syncChildren = Boolean.TRUE.equals(op.getSyncChildren());
        List<ApikeyDB> children = syncChildren ? listChildren(op.getCode()) : new ArrayList<>();
        if(syncChildren) {
            // 同步更新子 ak 的管理人（含操作人审计信息）
            apikeyRepo.syncManagerToChildren(op.getCode(), db);
        }
        List<String> affectedCodes = collectAffectedCodes(op.getCode(), children);
        boolean managerChanged = !StringUtils.equals(StringUtils.defaultString(existing.getManagerCode()), db.getManagerCode())
                || !StringUtils.equals(StringUtils.defaultString(existing.getManagerName()), db.getManagerName());
        if(managerChanged) {
            apikeyChangeLogRepo.insertManagerChangeLog(existing, affectedCodes, db.getManagerCode(), db.getManagerName(), op.getReason(), BellaContext.getOperator());
        }
        // 清除主 ak 及所有子 ak 的缓存（manager 变更影响权限校验）
        ApikeyService self = applicationContext.getBean(ApikeyService.class);
        self.clearApikeyCache(existing.getAkSha());
        children.forEach(child -> self.clearApikeyCache(child.getAkSha()));
    }

    private void checkPermission(String code, AkOperation operation) {
        ApikeyDB db = apikeyRepo.queryByUniqueKey(code);
        Assert.notNull(db, "AK不存在");
        akPermissionChecker.check(db, operation);
    }

    public Page<ApikeyDB> pageApikey(ApikeyOps.ApikeyCondition condition) {
        if (!fillApikeyPermission(condition)) {
            fillPermissionCode(condition, false);
        }
        fillManagerCode(condition);
        fillOwnerOrManagerCode(condition);
        return apikeyRepo.pageAccessKeys(condition);
    }

    /**
     * ApikeyCondition 专属权限填充，处理 parentCode / managerCode / ownerOrManagerCode
     * 三种无需叠加 personalCode 的场景。
     *
     * @return true 表示权限已由本方法完整处理，调用方无需再调 fillPermissionCode；
     *         false 表示本方法未处理，调用方继续走 fillPermissionCode 通用逻辑。
     */
    private boolean fillApikeyPermission(ApikeyOps.ApikeyCondition condition) {
        Operator op = BellaContext.getOperatorIgnoreNull();

        if (StringUtils.isNotEmpty(condition.getParentCode())) {
            // 查子AK：校验当前用户对父AK有 QUERY 权限，子AK ownerType 不受限，不叠加 personalCode
            // Operator 路径：显式校验；AK 路径：fillPermissionCode 内会通过 personalCode/ownerCode 隐式校验
            if (!akPermissionChecker.hasAdminPermission()) {
                checkPermission(condition.getParentCode(), AkOperation.QUERY);
            }
            return true;
        }
        if (StringUtils.isNotEmpty(condition.getManagerCode())) {
            // 按 managerCode 筛选：由 fillManagerCode 负责校验，不叠加 personalCode（否则会过滤掉他人/组织的AK）
            return true;
        }
        if (StringUtils.isNotEmpty(condition.getOwnerOrManagerCode())) {
            // “我管理的”顶层AK：由 fillOwnerOrManagerCode 限定为当前用户，不叠加 personalCode
            return true;
        }
        return false;
    }

    /**
     * 对 managerCode 筛选进行权限校验：
     * - Console 登录态普通用户只能查自己作为管理人的 AK（managerCode 必须等于自己的 userId）
     * - 管理员或 SYSTEM AK 不受限制
     */
    private void fillManagerCode(ApikeyOps.ApikeyCondition condition) {
        if(StringUtils.isEmpty(condition.getManagerCode()) && StringUtils.isEmpty(condition.getManagerSearch())) {
            return;
        }
        Operator op = BellaContext.getOperatorIgnoreNull();
        // 管理员（含 SYSTEM AK）不受限制
        if(akPermissionChecker.hasAdminPermission()) {
            return;
        }
        String userId = op.getUserId().toString();
        if(StringUtils.isNotEmpty(condition.getManagerCode())) {
            Assert.isTrue(userId.equals(condition.getManagerCode()), "没有操作权限");
        }
        // 普通用户不允许使用 managerSearch 模糊查询
        if(StringUtils.isNotEmpty(condition.getManagerSearch())) {
            throw new BellaException.AuthorizationException("没有操作权限");
        }
    }

    /**
     * 对 ownerOrManagerCode 筛选进行权限填充：
     * - Console 登录态普通用户始终使用后端解析出的本人 userCode，忽略前端传入值
     * - 管理员或 SYSTEM AK 保留显式查询值
     */
    private void fillOwnerOrManagerCode(ApikeyOps.ApikeyCondition condition) {
        if(StringUtils.isEmpty(condition.getOwnerOrManagerCode()) || akPermissionChecker.hasAdminPermission()) {
            return;
        }
        condition.setOwnerOrManagerCode(resolveCurrentUserCode());
    }

    public void fillPermissionCode(PermissionCondition condition, boolean apikeyFirst) {
        ApikeyInfo apikeyInfo = EndpointContext.getApikeyIgnoreNull();
        Operator op = BellaContext.getOperatorIgnoreNull();
        if(apikeyInfo == null || (!apikeyFirst && op != null)) {
            if(op == null || CollectionUtils.isNotEmpty(condition.getOrgCodes()) || StringUtils.isNotEmpty(condition.getProjectCode())) {
                throw new BellaException.AuthorizationException("没有操作权限");
            }
            if(!akPermissionChecker.hasAdminPermission()) {
                if(StringUtils.isNotEmpty(condition.getPersonalCode())) {
                    Assert.isTrue(op.getUserId().toString().equals(condition.getPersonalCode()), "没有操作权限");
                } else {
                    // 默认只查自己 own 的 AK
                    condition.setPersonalCode(op.getUserId().toString());
                }
            }
            return;
        }
        Set<String> orgCodes = ORG.equals(apikeyInfo.getOwnerType())
                ? Collections.singleton(apikeyInfo.getOwnerCode())
                : Collections.emptySet();

        if(StringUtils.isEmpty(condition.getPersonalCode())) {
            if(apikeyInfo.getOwnerType().equals(PERSON)) {
                condition.setPersonalCode(apikeyInfo.getOwnerCode());
            }
        } else {
            validateUserPermission(apikeyInfo, condition.getPersonalCode());
        }

        if(CollectionUtils.isEmpty(condition.getOrgCodes())) {
            condition.setOrgCodes(orgCodes);
        } else {
            validateOrgPermission(apikeyInfo, condition.getOrgCodes(), orgCodes);
        }

        if(StringUtils.isEmpty(condition.getProjectCode())) {
            if(apikeyInfo.getOwnerType().equals(PROJECT)) {
                condition.setProjectCode(apikeyInfo.getOwnerCode());
            }
        } else {
            validateProjectPermission(apikeyInfo, condition.getProjectCode());
        }
    }

    private void validateUserPermission(ApikeyInfo apikeyInfo, String personalCode) {
        if(apikeyInfo.getOwnerType().equals(SYSTEM) || ((apikeyInfo.getOwnerType().equals(PERSON) || apikeyInfo.getOwnerType().equals(CONSOLE))
                && personalCode.equals(apikeyInfo.getOwnerCode()))) {
            return;
        }
        throw new BellaException.AuthorizationException("没有操作权限");
    }

    private void validateOrgPermission(ApikeyInfo apikeyInfo, Set<String> conditionOrgCodes, Set<String> orgCodes) {
        if(apikeyInfo.getOwnerType().equals(SYSTEM) || CollectionUtils.isEmpty(conditionOrgCodes) || orgCodes.containsAll(conditionOrgCodes)) {
            return;
        }
        throw new BellaException.AuthorizationException("没有操作权限");
    }

    private void validateProjectPermission(ApikeyInfo apikeyInfo, String projectCode) {
        if(apikeyInfo.getOwnerType().equals(SYSTEM) || (apikeyInfo.getOwnerType().equals(PROJECT) && projectCode.equals(apikeyInfo.getOwnerCode()))) {
            return;
        }
        throw new BellaException.AuthorizationException("没有操作权限");
    }

    @Cached(name = apikeyCacheKey, key = "#sha")
    public ApikeyInfo queryWithCache(String sha) {
        ApikeyInfo apikeyInfo = apikeyRepo.queryBySha(sha);
        if(apikeyInfo == null || (apikeyInfo.getStatus().equals(INACTIVE))) {
            return null;
        }
        return apikeyInfo;
    }

    /**
     * 转移API Key所有者
     * 注意：缓存清理操作在事务外执行，避免影响事务
     *
     * @param op              转移操作参数
     * @param currentOperator 当前操作者
     *
     * @return 是否成功
     */
    @Transactional
    public boolean transferApikeyOwner(TransferApikeyOwnerOp op, Operator currentOperator) {
        // 1. 验证API Key是否存在且为主API Key
        ApikeyInfo apikeyInfo = apikeyRepo.queryByCode(op.getAkCode());
        if(apikeyInfo == null) {
            throw new BellaException.AuthorizationException("API Key不存在");
        }

        if(StringUtils.isNotEmpty(apikeyInfo.getParentCode())) {
            throw new BellaException.AuthorizationException("子API Key不允许转移，只能转移主API Key");
        }

        if(!ACTIVE.equals(apikeyInfo.getStatus())) {
            throw new BellaException.AuthorizationException("API Key状态不允许转移");
        }

        // 只有个人类型的API Key才能转移
        if(!PERSON.equals(apikeyInfo.getOwnerType())) {
            throw new BellaException.AuthorizationException("只有个人类型的API Key才能转移");
        }

        // 2. 统一权限检查
        akPermissionChecker.check(apikeyInfo, AkOperation.TRANSFER);

        // 3. 查找并验证目标用户
        UserDB targetUser = findAndValidateTargetUser(op);

        // 4. 计算目标用户的 ownerCode，规则同上（双轨制，见 updateManager 注释）
        String newOwnerCode;
        if(StringUtils.equals(currentOperator.getSourceId(), String.valueOf(currentOperator.getUserId()))) {
            newOwnerCode = targetUser.getSourceId();
        } else {
            newOwnerCode = targetUser.getId().toString();
        }

        Assert.isTrue(!apikeyInfo.getOwnerCode().equals(newOwnerCode), "不能将ak转交给原所有者");

        // 5. 记录转移前的状态用于审计
        String fromOwnerType = apikeyInfo.getOwnerType();
        String fromOwnerCode = apikeyInfo.getOwnerCode();
        String fromOwnerName = apikeyInfo.getOwnerName();

        // 6. 更新主API Key和所有子API Key的所有者信息
        ApikeyDB updateDB = new ApikeyDB();
        updateDB.setOwnerType(PERSON);
        updateDB.setOwnerCode(newOwnerCode);
        updateDB.setOwnerName(StringUtils.defaultIfEmpty(targetUser.getUserName(), "用户" + targetUser.getId()));
        updateDB.setMuid(currentOperator.getUserId());
        updateDB.setMuName(currentOperator.getUserName());

        // 更新主API Key
        apikeyRepo.update(updateDB, op.getAkCode());

        // 批量更新所有子API Key
        apikeyRepo.batchUpdateByParentCode(updateDB, op.getAkCode());

        // 7. 记录转移日志
        ApikeyTransferLog transferLog = ApikeyTransferLog.builder()
                .akCode(op.getAkCode())
                .fromOwnerType(fromOwnerType)
                .fromOwnerCode(fromOwnerCode)
                .fromOwnerName(fromOwnerName)
                .toOwnerType(PERSON)
                .toOwnerCode(newOwnerCode)
                .toOwnerName(StringUtils.defaultIfEmpty(targetUser.getUserName(), "用户" + targetUser.getId()))
                .transferReason(StringUtils.defaultString(op.getTransferReason(), ""))
                .status("completed")
                .operatorUid(currentOperator.getUserId())
                .operatorName(currentOperator.getUserName())
                .build();

        apikeyTransferLogRepo.insertTransferLog(transferLog);
        apikeyChangeLogRepo.insert(ApikeyChangeLog.builder()
                .actionType("owner_transfer")
                .akCode(op.getAkCode())
                .affectedCodes(JacksonUtils.serialize(collectAffectedCodes(op.getAkCode(), listChildren(op.getAkCode()))))
                .fromOwnerType(StringUtils.defaultString(fromOwnerType))
                .fromOwnerCode(StringUtils.defaultString(fromOwnerCode))
                .fromOwnerName(StringUtils.defaultString(fromOwnerName))
                .toOwnerType(StringUtils.defaultString(PERSON))
                .toOwnerCode(StringUtils.defaultString(newOwnerCode))
                .toOwnerName(StringUtils.defaultString(updateDB.getOwnerName()))
                .fromParentCode(StringUtils.defaultString(apikeyInfo.getParentCode()))
                .toParentCode(StringUtils.defaultString(apikeyInfo.getParentCode()))
                .fromManagerCode(StringUtils.defaultString(apikeyInfo.getManagerCode()))
                .fromManagerName(StringUtils.defaultString(apikeyInfo.getManagerName()))
                .toManagerCode(StringUtils.defaultString(apikeyInfo.getManagerCode()))
                .toManagerName(StringUtils.defaultString(apikeyInfo.getManagerName()))
                .reason(StringUtils.defaultString(op.getTransferReason()))
                .status("completed")
                .operatorUid(currentOperator.getUserId())
                .operatorName(currentOperator.getUserName())
                .build());

        // 8. 发布API Key转移事件（事务提交后自动处理）
        ApiKeyTransferEvent event = ApiKeyTransferEvent.of(op.getAkCode(), fromOwnerCode, fromOwnerName,
                newOwnerCode, updateDB.getOwnerName(),
                StringUtils.defaultString(op.getTransferReason(), ""),
                currentOperator.getUserId(), currentOperator.getUserName());
        eventPublisher.publishEvent(event);

        return true;
    }

    /**
     * 获取API Key转移历史
     *
     * @param akCode API Key编码
     *
     * @return 转移历史列表
     */
    public List<ApikeyTransferLog> getTransferHistory(String akCode) {
        // 验证权限：只有API Key所有者或系统管理员可以查看转移历史
        ApikeyInfo apikeyInfo = apikeyRepo.queryByCode(akCode);
        if(apikeyInfo == null) {
            throw new BellaException.AuthorizationException("API Key不存在");
        }

        akPermissionChecker.check(apikeyInfo, AkOperation.VIEW_TRANSFER_HISTORY);

        return apikeyTransferLogRepo.queryByAkCode(akCode);
    }

    public List<ApikeyChangeLog> getChangeHistory(String akCode) {
        Assert.hasText(akCode, "API Key编码不能为空");
        checkPermission(akCode, AkOperation.VIEW_CHANGE_HISTORY);
        return apikeyChangeLogRepo.queryByAkCode(akCode);
    }

    /**
     * 清除API Key相关缓存
     */
    @CacheInvalidate(name = apikeyCacheKey, key = "#sha")
    public void clearApikeyCache(String sha) {
        // 方法体为空，注解会处理缓存更新
    }

    /**
     * 查找并验证目标用户
     *
     * @param op 转移操作请求
     *
     * @return 目标用户信息
     */
    private UserDB findAndValidateTargetUser(TransferApikeyOwnerOp op) {
        UserDB targetUser;

        // 方式1: 通过用户ID查找
        if(op.getTargetUserId() != null && op.getTargetUserId() > 0) {
            targetUser = userRepo.queryById(op.getTargetUserId());
        }
        // 方式2: 通过source + sourceId查找
        else if(StringUtils.isNotEmpty(op.getTargetUserSource()) && StringUtils.isNotEmpty(op.getTargetUserSourceId())) {
            targetUser = userRepo.queryBySourceAndSourceId(op.getTargetUserSource(), op.getTargetUserSourceId());
        }
        // 方式3: 通过source + email查找
        else if(StringUtils.isNotEmpty(op.getTargetUserSource()) && StringUtils.isNotEmpty(op.getTargetUserEmail())) {
            targetUser = userRepo.queryBySourceAndEmail(op.getTargetUserSource(), op.getTargetUserEmail());
        } else {
            throw new BellaException.AuthorizationException("必须指定目标用户：可使用用户ID、source+sourceId或source+email");
        }

        if(targetUser == null) {
            throw new BellaException.AuthorizationException("目标用户不存在");
        }

        return targetUser;
    }

    /**
     * 根据当前操作者的登录场景（CAS/OAuth）将目标用户解析为对应的 userCode。
     * CAS 场景（sourceId == userId）存 sourceId；OAuth 场景存 userId。
     * TODO: 后续应统一规范为只存 sourceId，消除双轨制，届期需做历史数据迁移。
     */
    private String resolveUserCode(Operator currentOperator, UserDB targetUser) {
        if(StringUtils.equals(currentOperator.getSourceId(), String.valueOf(currentOperator.getUserId()))) {
            return targetUser.getSourceId();
        }
        return targetUser.getId().toString();
    }

    private List<ApikeyDB> listChildren(String parentCode) {
        ApikeyOps.ApikeyCondition childCondition = new ApikeyOps.ApikeyCondition();
        childCondition.setParentCode(parentCode);
        return apikeyRepo.listAccessKeys(childCondition);
    }

    private List<String> collectAffectedCodes(String code, List<ApikeyDB> children) {
        List<String> affectedCodes = new ArrayList<>();
        affectedCodes.add(code);
        if(CollectionUtils.isNotEmpty(children)) {
            children.forEach(child -> affectedCodes.add(child.getCode()));
        }
        return affectedCodes;
    }

}
