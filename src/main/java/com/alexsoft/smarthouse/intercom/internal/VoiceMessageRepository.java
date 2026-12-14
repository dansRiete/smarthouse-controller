package com.alexsoft.smarthouse.intercom.internal;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface VoiceMessageRepository extends JpaRepository<VoiceMessage, Long> {

    interface VoiceMessageMetadata {
        Long getId();
        VoiceMessage.Direction getDirection();
        String getSender();
        String getRecipient();
        String getMimeType();
        Integer getDurationSeconds();
        boolean isPlayed();
        LocalDateTime getCreatedAtUtc();
    }

    @Query("""
            SELECT v.id AS id, v.direction AS direction, v.sender AS sender, v.recipient AS recipient,
                   v.mimeType AS mimeType, v.durationSeconds AS durationSeconds,
                   v.played AS played, v.createdAtUtc AS createdAtUtc
            FROM VoiceMessage v
            ORDER BY v.createdAtUtc DESC, v.id DESC
            """)
    List<VoiceMessageMetadata> findRecentMetadata(Pageable pageable);

    @Query("""
            SELECT v.id AS id, v.direction AS direction, v.sender AS sender, v.recipient AS recipient,
                   v.mimeType AS mimeType, v.durationSeconds AS durationSeconds,
                   v.played AS played, v.createdAtUtc AS createdAtUtc
            FROM VoiceMessage v
            WHERE v.direction = :direction AND v.played = false
            ORDER BY v.createdAtUtc DESC, v.id DESC
            """)
    List<VoiceMessageMetadata> findUnplayedMetadataByDirection(
            @Param("direction") VoiceMessage.Direction direction,
            Pageable pageable
    );

    interface SenderUnreadCount {
        String getSender();
        long getUnreadCount();
    }

    long countByDirectionAndPlayedFalse(VoiceMessage.Direction direction);

    @Query("""
            SELECT LOWER(v.sender) AS sender, COUNT(v) AS unreadCount
            FROM VoiceMessage v
            WHERE v.direction = :direction AND v.played = false
            GROUP BY LOWER(v.sender)
            """)
    List<SenderUnreadCount> countUnplayedBySender(@Param("direction") VoiceMessage.Direction direction);

    boolean existsByTelegramChatIdAndTelegramMessageId(String telegramChatId, Long telegramMessageId);

    @Query("SELECT v FROM VoiceMessage v WHERE v.id = :id")
    Optional<VoiceMessage> findWithAudioById(@Param("id") Long id);

    @Modifying
    @Query("UPDATE VoiceMessage v SET v.played = true WHERE v.id = :id")
    int markPlayed(@Param("id") Long id);
}
