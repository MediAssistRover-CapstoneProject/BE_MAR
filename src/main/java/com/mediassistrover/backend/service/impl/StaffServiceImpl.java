package com.mediassistrover.backend.service.impl;

import com.mediassistrover.backend.dto.account.request.StaffRequests;
import com.mediassistrover.backend.dto.account.response.StaffResponse;
import com.mediassistrover.backend.entity.*;
import com.mediassistrover.backend.enums.*;
import com.mediassistrover.backend.exception.*;
import com.mediassistrover.backend.mapper.StaffMapper;
import com.mediassistrover.backend.repository.*;
import com.mediassistrover.backend.service.*;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.*;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.*;
import java.util.*;
import com.mediassistrover.backend.storage.S3ObjectStorageService;

@Service @RequiredArgsConstructor @Transactional(readOnly=true)
public class StaffServiceImpl implements StaffService {
    private final AccountRepository accounts;
    private final StaffProfileRepository profiles;
    private final PasswordEncoder encoder;
    private final StaffMapper mapper;
    private final RefreshTokenService refreshTokens;
    private final AuditService audit;
    private final Clock clock;
    private final S3ObjectStorageService storage;
    private final StaffHardDeleteService hardDeleteService;
    private final RobotRepository robots;

    @Override @Transactional
    public StaffResponse create(StaffRequests.Create r, UUID actorId, RequestMetadata md) {
        String username=r.username().trim().toLowerCase(Locale.ROOT);
        String email=r.email().trim().toLowerCase(Locale.ROOT);
        String phone=phone(r.phone());
        if(accounts.existsByUsernameIgnoreCase(username)) throw new ConflictException("Username already exists");
        unique(null,email,phone,r.staffCode().trim());
        Account account=Account.builder().accountCode("STF-"+UUID.randomUUID())
                .username(username).fullName(r.fullName().trim()).email(email).phone(phone)
                .role(Role.STAFF).authProvider(AuthProvider.LOCAL).status(AccountStatus.ACTIVE)
                .passwordHash(encoder.encode(r.temporaryPassword())).mustChangePassword(true)
                .passwordChangedAt(Instant.now(clock)).build();
        updateRobotPermissions(account, r.patrolScheduleRobotIds(), r.batteryTestRobotIds());
        account=accounts.save(account);
        StaffProfile profile=profiles.save(StaffProfile.builder().account(account).staffCode(r.staffCode().trim())
                .departmentCode(r.departmentCode()).jobTitle(r.jobTitle()).contactExtension(r.contactExtension())
                .url(staffImageUrl(r.url()))
                .active(true).build());
        record(actorId,"STAFF_CREATED",profile,md);
        return mapper.toResponse(profile);
    }
    @Override @Transactional
    public StaffResponse update(UUID id, StaffRequests.Update r, UUID actorId, RequestMetadata md) {
        StaffProfile profile=require(id); Account account=profile.getAccount();
        String email=r.email().trim().toLowerCase(Locale.ROOT), phone=phone(r.phone());
        unique(profile,email,phone,r.staffCode().trim());
        updateRobotPermissions(account, r.patrolScheduleRobotIds(), r.batteryTestRobotIds());
        account.setFullName(r.fullName().trim());account.setEmail(email);account.setPhone(phone);
        profile.setStaffCode(r.staffCode().trim());profile.setDepartmentCode(r.departmentCode());
        profile.setJobTitle(r.jobTitle());profile.setContactExtension(r.contactExtension());
        if(r.hasUrl())profile.setUrl(staffImageUrl(r.url()));
        record(actorId,"STAFF_UPDATED",profile,md);return mapper.toResponse(profile);
    }
    @Override public StaffResponse get(UUID id,boolean includeDeleted){StaffProfile profile=require(id);if(!includeDeleted&&!profile.isActive())throw new ResourceNotFoundException("Staff not found");return mapper.toResponse(profile);}
    @Override public Page<StaffResponse> list(boolean includeDeleted,Pageable p){return(includeDeleted?profiles.findAll(p):profiles.findByActiveTrue(p)).map(mapper::toResponse);}
    @Override @Transactional
    public StaffResponse deactivate(UUID id,String reason,UUID actorId,RequestMetadata md){
        StaffProfile profile=require(id);Account account=profile.getAccount();
        if(!profile.isActive() && account.getStatus()==AccountStatus.INACTIVE)return mapper.toResponse(profile);
        profile.setActive(false);account.setStatus(AccountStatus.INACTIVE);
        account.setTokenVersion(account.getTokenVersion()+1);
        refreshTokens.revokeAll(account,RevocationReason.ACCOUNT_LOCKED);
        record(actorId,"STAFF_DEACTIVATED",profile,reason,md);
        return mapper.toResponse(profile);
    }
    @Override @Transactional
    public StaffResponse restore(UUID id,String reason,UUID actorId,RequestMetadata md){
        StaffProfile profile=require(id);Account account=profile.getAccount();
        if(profile.isActive()&&account.getStatus()==AccountStatus.ACTIVE)return mapper.toResponse(profile);
        if(account.getStatus()==AccountStatus.LOCKED)throw new BusinessRuleException("Locked staff must be unlocked before restore");
        profile.setActive(true);account.setStatus(AccountStatus.ACTIVE);
        record(actorId,"STAFF_RESTORED",profile,reason,md);
        return mapper.toResponse(profile);
    }
    @Override public com.mediassistrover.backend.dto.common.DeletionContracts.DeletionImpactResponse deletionImpact(UUID id){require(id);return hardDeleteService.impact(id);}
    @Override @Transactional public com.mediassistrover.backend.dto.common.DeletionContracts.HardDeleteResponse forceDelete(UUID id,String reason,UUID actorId,RequestMetadata md){
        StaffProfile profile=require(id);UUID accountId=profile.getAccount().getAccountId();
        if(accountId.equals(actorId))throw new BusinessRuleException("An account cannot permanently delete itself");
        var result=hardDeleteService.delete(id);
        Account actor=accounts.findById(actorId).orElseThrow(()->new ResourceNotFoundException("Account not found"));
        audit.record(actor,"STAFF_FORCE_DELETED","StaffProfile",id,null,Map.of("accountId",accountId,"reason",reason,"deleted",result.deleted()),md);
        return result;
    }
    private void unique(StaffProfile current,String email,String phone,String code){
        Account account=current==null?null:current.getAccount();
        if((account==null || !email.equalsIgnoreCase(account.getEmail())) && accounts.existsByEmailIgnoreCase(email))throw new ConflictException("Email already exists");
        if(phone!=null && (account==null || !phone.equals(account.getPhone())) && accounts.existsByPhone(phone))throw new ConflictException("Phone already exists");
        if((current==null || !code.equalsIgnoreCase(current.getStaffCode())) && profiles.existsByStaffCodeIgnoreCase(code))throw new ConflictException("Staff code already exists");
    }
    private String phone(String value){return value==null||value.isBlank()?null:value.trim().replaceAll("[ .-]","");}
    private String staffImageUrl(String value){if(value==null||value.isBlank())return null;String normalized=value.trim();try{storage.keyFromPublicUrl(normalized,Set.of("images"));return normalized;}catch(IllegalArgumentException e){throw new BusinessRuleException("url must be a fixed image URL from the configured S3 bucket");}}
    private StaffProfile require(UUID id){return profiles.findById(id).orElseThrow(()->new ResourceNotFoundException("Staff not found"));}
    private void updateRobotPermissions(Account account, Set<UUID> patrolIds, Set<UUID> batteryIds) {
        Set<UUID> ids = new HashSet<>();
        if (patrolIds != null) ids.addAll(patrolIds);
        if (batteryIds != null) ids.addAll(batteryIds);
        if (!ids.isEmpty() && robots.findAllById(ids).stream()
                .filter(robot -> robot.getStatus() != RobotStatus.RETIRED).count() != ids.size()) {
            throw new BusinessRuleException("Staff robot permissions require existing, non-retired robots");
        }
        if (patrolIds != null) account.setPatrolScheduleRobotIds(Set.copyOf(patrolIds));
        if (batteryIds != null) account.setBatteryTestRobotIds(Set.copyOf(batteryIds));
    }

    private void record(UUID actorId,String action,StaffProfile profile,RequestMetadata md){
        Account actor=accounts.findById(actorId).orElseThrow(()->new ResourceNotFoundException("Account not found"));
        Account account = profile.getAccount();
        audit.record(actor, action, "StaffProfile", profile.getStaffProfileId(), null, Map.of(
                "accountId", account.getAccountId(), "active", profile.isActive(),
                "patrolScheduleRobotIds", account.getPatrolScheduleRobotIds(),
                "batteryTestRobotIds", account.getBatteryTestRobotIds()), md);
    }
    private void record(UUID actorId,String action,StaffProfile profile,String reason,RequestMetadata md){
        Account actor=accounts.findById(actorId).orElseThrow(()->new ResourceNotFoundException("Account not found"));
        audit.record(actor,action,"StaffProfile",profile.getStaffProfileId(),null,Map.of("accountId",profile.getAccount().getAccountId(),"active",profile.isActive(),"reason",reason),md);
    }
}
