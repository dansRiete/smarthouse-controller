package com.alexsoft.smarthouse.intercom.internal;

import com.alexsoft.smarthouse.core.GlobalSetting;
import com.alexsoft.smarthouse.core.GlobalSettingRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.client.RestTemplate;

import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TelegramVoiceBridgeServiceTest {

    @Mock RestTemplate restTemplate;
    @Mock VoiceMessageRepository voiceMessageRepository;
    @Mock GlobalSettingRepository globalSettingRepository;

    @Test
    void parseRecipients_supportsMultipleNamedRecipientsAndSingleFallback() {
        List<TelegramVoiceBridgeService.TelegramRecipient> multi =
                TelegramVoiceBridgeService.parseRecipients("Alex:111, Maria:222", "", "Alex");
        assertThat(multi, hasSize(2));
        assertThat(multi.get(0).id(), is("alex"));
        assertThat(multi.get(0).name(), is("Alex"));
        assertThat(multi.get(0).chatId(), is("111"));
        assertThat(multi.get(1).id(), is("maria"));
        assertThat(multi.get(1).name(), is("Maria"));
        assertThat(multi.get(1).chatId(), is("222"));

        List<TelegramVoiceBridgeService.TelegramRecipient> single =
                TelegramVoiceBridgeService.parseRecipients("", "999", "Alex");
        assertThat(single, hasSize(1));
        assertThat(single.get(0).id(), is("alex"));
        assertThat(single.get(0).chatId(), is("999"));
    }

    @Test
    void processUpdatesJson_savesAuthorizedVoiceAndIgnoresUnauthorizedChat() throws Exception {
        TelegramVoiceBridgeService bridge = new TelegramVoiceBridgeService(
                restTemplate,
                new ObjectMapper(),
                voiceMessageRepository,
                globalSettingRepository,
                "TEST_TOKEN",
                "Alex:111,Maria:222",
                "",
                "Alex",
                "https://api.telegram.org"
        );

        String updatesJson = """
                {
                  "ok": true,
                  "result": [
                    {
                      "update_id": 500,
                      "message": {
                        "message_id": 42,
                        "date": 1765740000,
                        "chat": { "id": 999 },
                        "voice": { "file_id": "UNAUTH", "duration": 5, "mime_type": "audio/ogg" }
                      }
                    },
                    {
                      "update_id": 501,
                      "message": {
                        "message_id": 43,
                        "date": 1765740010,
                        "chat": { "id": 222 },
                        "voice": { "file_id": "FILE_OK", "duration": 9, "mime_type": "audio/ogg" }
                      }
                    }
                  ]
                }
                """;

        when(voiceMessageRepository.existsByTelegramChatIdAndTelegramMessageId("222", 43L)).thenReturn(false);
        when(restTemplate.getForObject(contains("getFile?file_id=FILE_OK"), eq(String.class)))
                .thenReturn("{\"ok\":true,\"result\":{\"file_path\":\"voice/file_1.oga\"}}");
        when(restTemplate.getForObject(contains("/file/botTEST_TOKEN/voice/file_1.oga"), eq(byte[].class)))
                .thenReturn("OggS-fake-audio".getBytes());
        when(voiceMessageRepository.save(any())).thenAnswer(inv -> {
            VoiceMessage vm = inv.getArgument(0);
            vm.setId(7L);
            return vm;
        });

        bridge.processUpdatesJson(updatesJson);

        ArgumentCaptor<VoiceMessage> captor = ArgumentCaptor.forClass(VoiceMessage.class);
        verify(voiceMessageRepository).save(captor.capture());
        VoiceMessage saved = captor.getValue();
        assertThat(saved.getDirection(), is(VoiceMessage.Direction.FROM_TELEGRAM));
        assertThat(saved.getSender(), is("Maria"));
        assertThat(saved.getRecipient(), is("Home Panel"));
        assertThat(saved.getDurationSeconds(), is(9));
        assertThat(saved.isPlayed(), is(false));
        assertThat(saved.getTelegramChatId(), is("222"));

        verify(restTemplate, never()).getForObject(contains("UNAUTH"), eq(String.class));
        verify(globalSettingRepository).save(argThat(gs ->
                TelegramVoiceBridgeService.LAST_UPDATE_ID_KEY.equals(gs.getKey())
                        && "501".equals(gs.getValue())));
    }
}
