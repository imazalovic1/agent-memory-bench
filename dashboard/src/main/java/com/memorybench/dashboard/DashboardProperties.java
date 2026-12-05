package com.memorybench.dashboard;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Map;

/** @param agents variant name -> agent-service base URL, for the live chat */
@ConfigurationProperties("dashboard")
record DashboardProperties(Map<String, String> agents) {
}
