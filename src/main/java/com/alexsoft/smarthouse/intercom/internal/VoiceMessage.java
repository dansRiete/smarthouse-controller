package com.alexsoft.smarthouse.intercom.internal;

import jakarta.persistence.Basic;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Entity
@Table(name = "voice_message", schema = "main")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class VoiceMessage {

    public enum Direction {
        FROM_PANEL,
        FROM_TELEGRAM
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 24)
    private Direction direction;

    @Column(nullable = false, length = 64)
    private String sender;

    @Column(length = 64)
    private String recipient;

    @Column(name = "mime_type", nullable = false, length = 64)
    private String mimeType;

    @Column(name = "duration_seconds")
    private Integer durationSeconds;

    @Basic(fetch = FetchType.LAZY)
    @Column(name = "audio_data", nullable = false, columnDefinition = "BYTEA")
    private byte[] audioData;

    @Column(nullable = false)
    private boolean played;

    @Column(name = "telegram_chat_id", length = 64)
    private String telegramChatId;

    @Column(name = "telegram_message_id")
    private Long telegramMessageId;

    @Column(name = "created_at_utc", nullable = false)
    private LocalDateTime createdAtUtc;
}
