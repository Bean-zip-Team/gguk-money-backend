package com.ggukmoney.beanzip.domain.friend.service;

import com.ggukmoney.beanzip.domain.friend.dto.response.FriendProfileResponse;
import com.ggukmoney.beanzip.domain.friend.dto.response.InviteAcceptResponse;
import com.ggukmoney.beanzip.domain.friend.dto.response.InviteAckResponse;
import com.ggukmoney.beanzip.domain.friend.dto.response.InvitePreviewResponse;
import com.ggukmoney.beanzip.domain.friend.dto.response.InviteSignupResponse;
import com.ggukmoney.beanzip.domain.friend.dto.response.InviteSuccessListResponse;
import com.ggukmoney.beanzip.domain.friend.entity.Friendship;
import com.ggukmoney.beanzip.domain.friend.entity.Invite;
import com.ggukmoney.beanzip.domain.friend.repository.CheerRepository;
import com.ggukmoney.beanzip.domain.friend.repository.InviteRepository;
import com.ggukmoney.beanzip.domain.keycap.entity.ShardLedger;
import com.ggukmoney.beanzip.domain.keycap.service.KeycapBoxAccountService;
import com.ggukmoney.beanzip.domain.notification.entity.NotificationType;
import com.ggukmoney.beanzip.domain.notification.service.FriendNotificationService;
import com.ggukmoney.beanzip.domain.user.entity.AppUser;
import com.ggukmoney.beanzip.domain.user.service.UserRewardLock;
import com.ggukmoney.beanzip.global.config.FriendPolicyConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** 초대의 흐름: 링크 방문(PENDING) → 가입(SUCCESS) → 초대한 사람의 확인 (BEA-390). */
@Slf4j
@Service
@RequiredArgsConstructor
public class InviteService {

    /**
     * 한 사람 앞으로 쌓일 수 있는 PENDING 초대 수. 방문 기록은 로그인 없이 부를 수 있어서, 임의의
     * visitKey 로 반복 호출해도 테이블이 끝없이 늘지 않게 한다. 성공한 초대는 세지 않는다.
     */
    static final int PENDING_CAP_PER_INVITER = 500;
    /** 확인(ack) 요청 하나가 받는 ID 수이자, 안 읽은 목록이 한 번에 돌려주는 건수. */
    public static final int MAX_IDS_PER_REQUEST = 100;

    private final InviteRepository invites;
    private final InviteCodeService inviteCodes;
    private final CheerRepository cheers;
    private final FriendshipService friendships;
    private final KeycapBoxAccountService wallets;
    private final UserRewardLock userRewardLock;
    private final FriendNotificationService friendNotifications;
    private final FriendAccess friendAccess;
    private final FriendPolicyConfig policy;
    private final Clock clock;
    private final ZoneId businessZoneId;

    /**
     * 초대 링크로 앱이 열린 것을 남긴다.
     *
     * <p>없는 코드, 탈퇴한 초대자, 꺼진 기능, 이미 남긴 방문은 모두 조용히 넘어간다. 호출한 쪽에 차이를
     * 알려 주면 로그인 없이 초대 코드가 유효한지 알아낼 수 있다.
     */
    @Transactional
    public void recordVisit(String inviteCode, UUID visitKey) {
        if (!policy.friendsEnabled()) {
            return;
        }
        inviteCodes.findInviter(inviteCode).ifPresent(inviter -> invites.insertPendingIfAbsent(
                UUID.randomUUID(), inviter.getId(), visitKey, clock.instant(), PENDING_CAP_PER_INVITER));
    }

    /**
     * 로그인에 딸려 온 초대 코드를 처리한다. 로그인 트랜잭션이 끝난 뒤에 부른다.
     *
     * <ul>
     *   <li>새로 가입한 사람: 초대 성공. 친구가 되고, 가입한 사람은 조각을 바로 받는다. 초대한 사람의
     *       조각은 초대한 사람이 성공 모달을 볼 때 준다. 초대한 사람이 정지되어 있어도 가입한 사람은 받는다.</li>
     *   <li>이미 회원인 사람(탈퇴 후 재가입 포함): 아무 일도 하지 않는다. 앱이 {@link #preview} 로 확인을 받은 뒤
     *       {@link #accept} 로 친구가 된다. 링크만 눌러도 모르는 사람과 서로 실명이 보이는 친구가 되지 않게 한다
     *       (12/01 기획 확인).</li>
     *   <li>없는 코드, 내 코드, 탈퇴한 초대자, 꺼진 기능: 아무 일도 하지 않는다.</li>
     * </ul>
     *
     * <p>{@code rawVisitKey} 는 문자열 그대로 받는다. 형식이 틀리면 방문 기록과 잇지 않을 뿐이다.
     *
     * @return 초대가 성공했을 때만 그 결과
     */
    @Transactional
    public Optional<InviteSignupResponse> linkOnLogin(UUID userId, boolean newUser, String inviteCode, String rawVisitKey) {
        if (!newUser || !StringUtils.hasText(inviteCode) || !policy.friendsEnabled()) {
            return Optional.empty();
        }
        AppUser inviter = inviteCodes.findInviter(inviteCode).orElse(null);
        if (inviter == null || inviter.getId().equals(userId)) {
            return Optional.empty();
        }

        Instant now = clock.instant();
        UUID visitKey = parseUuid(rawVisitKey);
        int written = visitKey == null
                ? 0
                : invites.markSuccessForVisit(UUID.randomUUID(), inviter.getId(), userId, visitKey, now);
        boolean visitKeyAlreadyUsed = visitKey != null && written == 0;
        if (written == 0) {
            // 방문 기록과 잇지 못했다: visitKey 가 없거나, 같은 기기에서 다른 사람이 이미 그 방문으로 가입했다.
            written = invites.insertSuccess(UUID.randomUUID(), inviter.getId(), userId, now);
        }
        if (written == 0) {
            return Optional.empty();
        }
        if (visitKeyAlreadyUsed) {
            // 새 토스 계정이므로 초대 성공으로 센다. 다만 한 기기에서 여러 계정으로 가입하는 것은 부계정으로
            // 초대 보상을 모을 때의 모습이기도 해서, 운영이 찾아볼 수 있게 남긴다. 이 행은 visit_key 가 비어 있다.
            log.warn("INVITE_VISIT_KEY_REUSED inviterId={} inviteeId={}", inviter.getId(), userId);
        }
        Invite invite = invites.findByInviteeId(userId).orElseThrow();

        friendships.connect(userId, inviter.getId(), Friendship.Source.INVITE_SIGNUP);
        int reward = policy.inviteReward();
        if (reward > 0) {
            userRewardLock.acquire(userId);
            wallets.grantShards(
                    userId, reward, ShardLedger.Reason.INVITE_SUCCESS_INVITEE, invite.getPublicId().toString());
        }
        friendNotifications.enqueue(inviter.getId(), NotificationType.FRIEND_INVITE_SUCCESS);
        return Optional.of(new InviteSignupResponse(inviter.getId(), inviter.getNickname(), reward));
    }

    /**
     * 이미 회원인 사람이 확인 모달에서 수락했다({@link #accept}). 보상 없이 친구만 맺는다.
     *
     * @return 새로 친구가 됐으면 true. 이때만 초대한 사람에게 '친구 연결' 푸시가 간다
     */
    boolean befriend(UUID userId, UUID inviterId) {
        boolean connected = friendships.connect(userId, inviterId, Friendship.Source.INVITE_LINK);
        if (connected) {
            friendNotifications.enqueue(inviterId, NotificationType.FRIEND_INVITE_SUCCESS);
        }
        return connected;
    }

    /**
     * 이미 회원인 사람이 초대 링크로 들어왔을 때 확인 모달에 띄울 초대한 사람. 아무것도 바꾸지 않는다.
     *
     * <p>모달에 "○○님과 친구가 될까요?"를 쓰려면 아직 친구가 아니어도 이름을 보여 줘야 한다.
     */
    @Transactional(readOnly = true)
    public InvitePreviewResponse preview(UUID userId, String inviteCode) {
        AppUser inviter = requireInviter(userId, inviteCode);
        return new InvitePreviewResponse(
                new FriendProfileResponse(inviter.getId(), inviter.getNickname()),
                friendships.areFriends(userId, inviter.getId()));
    }

    /**
     * 이미 회원인 사람이 확인 모달에서 친구 되기를 눌렀다. 보상 없이 친구만 맺는다.
     *
     * <p>앱은 성공하거나 아래 두 오류를 받으면 보관한 초대 코드를 지운다.
     */
    @Transactional
    public InviteAcceptResponse accept(UUID userId, String inviteCode) {
        AppUser inviter = requireInviter(userId, inviteCode);
        boolean connected = befriend(userId, inviter.getId());
        return new InviteAcceptResponse(new FriendProfileResponse(inviter.getId(), inviter.getNickname()), !connected);
    }

    private AppUser requireInviter(UUID userId, String inviteCode) {
        AppUser inviter = inviteCodes.findInviter(inviteCode)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "INVITE_CODE_NOT_FOUND"));
        if (inviter.getId().equals(userId)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVITE_SELF");
        }
        return inviter;
    }

    /** 내 초대로 가입했고 내가 아직 확인하지 않은 친구들. */
    @Transactional(readOnly = true)
    public InviteSuccessListResponse unreadSuccesses(UUID userId) {
        Set<UUID> cheeredToday = Set.copyOf(
                cheers.findCheeredUserIds(userId, LocalDate.ofInstant(clock.instant(), businessZoneId)));
        List<InviteSuccessListResponse.Item> items = invites
                .findUnreadSuccesses(userId, PageRequest.of(0, MAX_IDS_PER_REQUEST)).stream()
                .map(row -> new InviteSuccessListResponse.Item(
                        row.getInviteId(),
                        new FriendProfileResponse(row.getUserId(), row.getName()),
                        cheeredToday.contains(row.getUserId())))
                .toList();
        return new InviteSuccessListResponse(items, policy.inviteReward());
    }

    /**
     * 초대 성공을 확인하고 초대한 사람의 조각을 준다.
     *
     * <p>앱은 성공 모달을 띄우기 직전에 부른다. 내 행을 잠그고 아직 확인하지 않은 건만 처리하므로 같은
     * 요청이 두 번 와도 한 번만 준다. 정지된 사용자는 확인만 되고 조각은 받지 못한다.
     */
    @Transactional
    public InviteAckResponse ackSuccesses(UUID userId, Collection<UUID> inviteIds) {
        AppUser inviter = userRewardLock.acquire(userId);
        friendAccess.requireNotWithdrawn(inviter);
        List<Invite> ackable = inviteIds.isEmpty() ? List.of() : invites.findAckable(userId, inviteIds);
        int rewardEach = inviter.getStatus() == AppUser.Status.SUSPENDED ? 0 : policy.inviteReward();
        Instant now = clock.instant();
        int granted = 0;
        for (Invite invite : ackable) {
            invite.markAcked(now);
            if (rewardEach > 0) {
                wallets.grantShards(
                        userId, rewardEach, ShardLedger.Reason.INVITE_SUCCESS_INVITER, invite.getPublicId().toString());
                granted += rewardEach;
            }
        }
        return new InviteAckResponse(granted, wallets.getAvailableShardBalance(userId));
    }

    private static UUID parseUuid(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }
}
