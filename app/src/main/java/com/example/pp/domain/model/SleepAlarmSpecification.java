package com.example.pp.domain.model;

import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class SleepAlarmSpecification {
    final long time;
    final int requestCode;
    final String reason;

    public SleepAlarmSpecification(long time, int requestCode, String reason) {
        this.time = time;
        this.requestCode = requestCode;
        this.reason = reason;
    }
}
