package dev.andre.homecontrol.web;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.validation.annotation.Validated;

/**
 * {@code home-control.events.*}: how often every event stream gets a heartbeat, so proxies keep it open and a page knows
 * after how much silence its stream is dead. At least a second; the heartbeat cannot be switched off.
 */
@ConfigurationProperties("home-control.events")
@Validated
public record EventStreamProperties(@DefaultValue("25s") @DurationMin(seconds = 1) Duration heartbeatInterval) {
}
