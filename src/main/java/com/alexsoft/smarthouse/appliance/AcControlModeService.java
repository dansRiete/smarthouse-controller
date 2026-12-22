package com.alexsoft.smarthouse.appliance;

import com.alexsoft.smarthouse.core.Event;
import com.alexsoft.smarthouse.core.EventRepository;
import com.alexsoft.smarthouse.core.GlobalSetting;
import com.alexsoft.smarthouse.core.GlobalSettingRepository;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;

@Service
@RequiredArgsConstructor
@Slf4j
public class AcControlModeService {

  public static final String SETTING_KEY = "ac_control_mode";

  private final GlobalSettingRepository globalSettingRepository;
  private final EventRepository eventRepository;

  private volatile AcControlMode mode = AcControlMode.TEMP;

  @PostConstruct
  public void loadPersistedMode() {
    if (globalSettingRepository == null) {
      return;
    }
    try {
      Optional<GlobalSetting> settingOpt = globalSettingRepository.findById(SETTING_KEY);
      if (settingOpt.isPresent() && settingOpt.get().getValue() != null && !settingOpt.get().getValue().isBlank()) {
        this.mode = AcControlMode.fromString(settingOpt.get().getValue());
        log.info("Restored AC control mode: {}", this.mode);
      }
    } catch (Exception e) {
      log.warn("Failed to restore persisted AC control mode, defaulting to TEMP", e);
      this.mode = AcControlMode.TEMP;
    }
  }

  public AcControlMode getMode() {
    return mode;
  }

  public boolean isHumidityMode() {
    return mode == AcControlMode.AH;
  }

  public AcControlMode setMode(AcControlMode newMode, LocalDateTime utc) {
    AcControlMode target = newMode != null ? newMode : AcControlMode.TEMP;
    AcControlMode previous = this.mode;
    this.mode = target;
    if (globalSettingRepository != null) {
      globalSettingRepository.save(GlobalSetting.builder()
          .key(SETTING_KEY)
          .value(target.name())
          .build());
    }
    if (previous != target) {
      log.info("AC control mode changed: {} -> {}", previous, target);
      if (eventRepository != null && utc != null) {
        eventRepository.save(Event.builder()
            .utcTime(utc)
            .type("ac.control-mode.changed")
            .device("AC")
            .data(Map.of("previous", previous.name(), "mode", target.name()))
            .build());
      }
    }
    return target;
  }
}
