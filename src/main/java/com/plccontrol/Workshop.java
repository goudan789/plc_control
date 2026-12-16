package com.plccontrol;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@org.springframework.scheduling.annotation.EnableScheduling
@SpringBootApplication
public class Workshop {
    public static void main(String[] args) {
        if (args.length > 0 && args[0].equals("monitor")) {
            HostMonitor.run();
            return;
        }
        SpringApplication.run(Workshop.class, args);
    }
}
