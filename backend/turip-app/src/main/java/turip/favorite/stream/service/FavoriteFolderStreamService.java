package turip.favorite.stream.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter.SseEventBuilder;
import org.springframework.web.util.DisconnectedClientHelper;
import turip.account.domain.Member;
import turip.common.exception.ErrorTag;
import turip.common.exception.custom.InternalServerException;
import turip.favorite.domain.event.ActionType;
import turip.favorite.service.FavoriteFolderAccountService;
import turip.favorite.service.FavoriteFolderService;
import turip.favorite.stream.controller.dto.response.ConnectStreamResponse;
import turip.favorite.stream.controller.dto.response.FolderUpdateStreamResponse;
import turip.favorite.stream.controller.dto.response.HeartbeatStreamResponse;
import turip.favorite.stream.controller.dto.response.MemberUpdateStreamResponse;

@Slf4j
@Service
@RequiredArgsConstructor
public class FavoriteFolderStreamService {

    private static final Long DEFAULT_TIMEOUT = 3 * 60 * 1000L; // 3분
    private static final String SSE_LOG_PREFIX = "[SSE] ";
    private final Map<Long, Map<String, SseEmitter>> emitters = new ConcurrentHashMap<>();
    private final Map<String, ScheduledFuture<?>> heartbeatSchedules = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler;
    private final FavoriteFolderService favoriteFolderService;
    private final FavoriteFolderAccountService favoriteFolderAccountService;
    @Value("${sse.heartbeat.interval:30}")
    private Long heartbeatInterval;

    public SseEmitter createEmitter(Long favoriteFolderId, Member member) {
        favoriteFolderService.validateFolderMembership(favoriteFolderId, member);
        SseEmitter emitter = new SseEmitter(DEFAULT_TIMEOUT);
        String emitterKey = getEmitterKey(favoriteFolderId, member.getId());

        registerEmitterCallbacks(favoriteFolderId, emitter, emitterKey);
        addEmitter(favoriteFolderId, emitterKey, emitter);

        sendConnectEvent(favoriteFolderId, emitter, emitterKey);
        return emitter;
    }

    public void sendFolderUpdateEvents(Long favoriteFolderId, ActionType actionType) {
        Map<String, SseEmitter> folderEmitters = validateAndGetFolderEmitters(
                favoriteFolderId);
        FolderUpdateStreamResponse response = FolderUpdateStreamResponse.of(favoriteFolderId, actionType);

        log.info(SSE_LOG_PREFIX + "폴더 업데이트 이벤트 전송 시작, folderId: {}, 연결된 사용자 수: {}", favoriteFolderId,
                folderEmitters.size());

        new ArrayList<>(folderEmitters.values()).forEach(emitter ->
                sendFolderUpdateEvent(favoriteFolderId, response, emitter)
        );
    }

    public void sendMemberUpdateEvents(Long favoriteFolderId, ActionType actionType) {
        Map<String, SseEmitter> folderEmitters = validateAndGetFolderEmitters(
                favoriteFolderId);
        List<Member> members = favoriteFolderAccountService.findMembersByFavoriteFolder(favoriteFolderId);
        MemberUpdateStreamResponse response = MemberUpdateStreamResponse.of(favoriteFolderId, actionType, members);

        log.info(SSE_LOG_PREFIX + "멤버 업데이트 이벤트 전송 시작, folderId: {}, action: {}", favoriteFolderId, actionType);

        new ArrayList<>(folderEmitters.values()).forEach(emitter ->
                sendMemberUpdateEvent(favoriteFolderId, response, emitter)
        );
    }

    public void closeAllEmittersForFolder(Long favoriteFolderId) {
        Map<String, SseEmitter> folderEmitters = emitters.remove(favoriteFolderId);
        if (folderEmitters != null) {
            new ArrayList<>(folderEmitters.values()).forEach(emitter -> {
                try {
                    emitter.complete();
                } catch (Exception e) {
                    log.warn(SSE_LOG_PREFIX + "Emitter close 실패", e);
                }
            });
        }
    }

    private Map<String, SseEmitter> validateAndGetFolderEmitters(Long favoriteFolderId) {
        Map<String, SseEmitter> folderEmitters = emitters.get(favoriteFolderId);
        if (folderEmitters == null || folderEmitters.isEmpty()) {
            log.info(SSE_LOG_PREFIX + "폴더에 연결된 사용자 없음, folderId: {}", favoriteFolderId);
            return Collections.emptyMap();
        }
        return folderEmitters;
    }

    private String getEmitterKey(Long favoriteFolderId, Long memberId) {
        return favoriteFolderId + ":" + memberId + ":" + System.currentTimeMillis();
    }

    private long getConnectionDurationMillis(String emitterKey) {
        long connectedAt = Long.parseLong(emitterKey.substring(emitterKey.lastIndexOf(':') + 1));
        return System.currentTimeMillis() - connectedAt;
    }

    private void registerEmitterCallbacks(Long favoriteFolderId, SseEmitter emitter, String emitterKey) {
        emitter.onCompletion(() -> {
            cancelHeartbeat(emitterKey);
            removeEmitter(favoriteFolderId, emitterKey);
            log.info(SSE_LOG_PREFIX + "클라이언트 연결 해제, emitterKey: {}", emitterKey);
        });

        emitter.onTimeout(() -> {
            emitter.complete();
            log.info(SSE_LOG_PREFIX + "연결 타임아웃, emitterKey: {}", emitterKey);
        });

        emitter.onError(e -> {
            cancelHeartbeat(emitterKey);
            removeEmitter(favoriteFolderId, emitterKey);
            if (DisconnectedClientHelper.isClientDisconnectedException(e)) {
                log.info(SSE_LOG_PREFIX + "클라이언트 연결 끊김, emitterKey: {}, durationMs: {}, reason: {}", emitterKey,
                        getConnectionDurationMillis(emitterKey), e.getMessage());
                return;
            }
            log.error(SSE_LOG_PREFIX + "연결 에러, emitterKey: {}", emitterKey, e);
        });
    }

    private void addEmitter(Long favoriteFolderId, String emitterKey, SseEmitter emitter) {
        emitters.compute(favoriteFolderId, (key, folderEmitters) -> {
            if (folderEmitters == null) {
                folderEmitters = new ConcurrentHashMap<>();
            }
            folderEmitters.put(emitterKey, emitter);
            return folderEmitters;
        });
    }

    private void sendConnectEvent(Long favoriteFolderId, SseEmitter emitter, String emitterKey) {
        try {
            ConnectStreamResponse response = ConnectStreamResponse.from(favoriteFolderId);

            SseEventBuilder event = SseEmitter.event()
                    .id(String.valueOf(System.currentTimeMillis()))
                    .name(StreamEventType.CONNECT.getName())
                    .data(response);

            emitter.send(event);
            startHeartbeat(emitterKey, emitter);
            log.info(SSE_LOG_PREFIX + "SSE 연결 성공, emitterKey: {}", emitterKey);
        } catch (Exception e) {
            log.error(SSE_LOG_PREFIX + "SSE 연결 실패, emitterKey: {}", emitterKey, e);
            emitter.completeWithError(e);
            removeEmitter(favoriteFolderId, emitterKey);
            throw new InternalServerException(ErrorTag.SSE_CONNECTION_ERROR);
        }
    }

    private void sendFolderUpdateEvent(Long favoriteFolderId, FolderUpdateStreamResponse response, SseEmitter emitter) {
        try {
            SseEventBuilder event = SseEmitter.event()
                    .id(String.valueOf(System.currentTimeMillis()))
                    .name(StreamEventType.FOLDER_UPDATE.getName())
                    .data(response);

            emitter.send(event);
        } catch (Exception e) {
            try {
                logSendFailure(e, "폴더 업데이트 이벤트 전송 실패, folderId: {}", favoriteFolderId);
                emitter.completeWithError(e);
            } catch (Exception completeException) {
                log.error(SSE_LOG_PREFIX + "completeWithError 실패, folderId: {}", favoriteFolderId, completeException);
            }
        }
    }

    private void sendMemberUpdateEvent(Long favoriteFolderId, MemberUpdateStreamResponse response, SseEmitter emitter) {
        try {
            SseEventBuilder event = SseEmitter.event()
                    .id(String.valueOf(System.currentTimeMillis()))
                    .name(StreamEventType.MEMBER_UPDATE.getName())
                    .data(response);

            emitter.send(event);
        } catch (Exception e) {
            try {
                logSendFailure(e, "멤버 업데이트 전송 실패, folderId: {}", favoriteFolderId);
                emitter.completeWithError(e);
            } catch (Exception completeException) {
                log.error(SSE_LOG_PREFIX + "completeWithError 실패, folderId: {}", favoriteFolderId, completeException);
            }
        }
    }

    private void removeEmitter(Long favoriteFolderId, String emitterKey) {
        emitters.computeIfPresent(favoriteFolderId, (key, folderEmitters) -> {
            folderEmitters.remove(emitterKey);
            log.info(SSE_LOG_PREFIX + "SSE 연결 해제, emitterKey: {}", emitterKey);
            if (folderEmitters.isEmpty()) {
                return null;
            }
            return folderEmitters;
        });
    }

    private void startHeartbeat(String emitterKey, SseEmitter emitter) {
        ScheduledFuture<?> scheduledFuture = scheduler.scheduleAtFixedRate(
                () -> sendHeartbeatEvent(emitter),
                heartbeatInterval,
                heartbeatInterval,
                TimeUnit.SECONDS
        );
        heartbeatSchedules.put(emitterKey, scheduledFuture);
    }

    private void cancelHeartbeat(String emitterKey) {
        ScheduledFuture<?> scheduledFuture = heartbeatSchedules.remove(emitterKey);
        if (scheduledFuture != null) {
            scheduledFuture.cancel(false);
        }
    }

    private void sendHeartbeatEvent(SseEmitter emitter) {
        try {
            SseEventBuilder event = SseEmitter.event()
                    .id(String.valueOf(System.currentTimeMillis()))
                    .name(StreamEventType.HEARTBEAT.getName())
                    .data(HeartbeatStreamResponse.create());
            emitter.send(event);
        } catch (Exception e) {
            if (DisconnectedClientHelper.isClientDisconnectedException(e)) {
                log.info(SSE_LOG_PREFIX + "끊긴 연결로 하트비트 전송 실패: {}", e.getMessage());
            } else {
                log.warn(SSE_LOG_PREFIX + "하트비트 전송 실패", e);
            }
            emitter.completeWithError(e);
        }
    }

    private void logSendFailure(Exception e, String message, Long favoriteFolderId) {
        if (DisconnectedClientHelper.isClientDisconnectedException(e)) {
            log.info(SSE_LOG_PREFIX + message + ", reason: {}", favoriteFolderId, e.getMessage());
            return;
        }
        log.error(SSE_LOG_PREFIX + message, favoriteFolderId, e);
    }
}
