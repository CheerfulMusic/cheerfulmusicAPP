package com.qingfeng.music.server.security;

import org.springframework.core.env.Environment;

/** Explicit deployment budgets. Recipient cooldowns and verification-attempt limits are not relaxed. */
public record LoginTrafficPolicy(int httpReadIpPerMinute, int httpWriteIpPerMinute,
        int smsCallbackIpPerMinute, int sendIpPerMinute, int verifyIpPerMinute,
        int sendGlobalPerMinute, int sendGlobalPerHour, int sendGlobalPerDay) {
    public LoginTrafficPolicy(int httpReadIpPerMinute, int httpWriteIpPerMinute,
            int smsCallbackIpPerMinute, int sendIpPerMinute, int verifyIpPerMinute,
            int sendGlobalPerMinute, int sendGlobalPerHour) {
        this(httpReadIpPerMinute,httpWriteIpPerMinute,smsCallbackIpPerMinute,sendIpPerMinute,verifyIpPerMinute,
                sendGlobalPerMinute,sendGlobalPerHour,0);
    }
    public LoginTrafficPolicy {
        for (int value : new int[]{httpReadIpPerMinute, httpWriteIpPerMinute, smsCallbackIpPerMinute,
                sendIpPerMinute, verifyIpPerMinute, sendGlobalPerMinute, sendGlobalPerHour}) {
            if (value < 1 || value > 100_000) throw new IllegalArgumentException("Invalid login traffic budget");
        }
        if (sendGlobalPerHour > 10_000 || sendGlobalPerDay < 0 || sendGlobalPerDay > 10_000) throw new IllegalArgumentException("Login sending budget exceeds safety ceiling");
    }

    public static LoginTrafficPolicy defaults() { return new LoginTrafficPolicy(180, 60, 600, 20, 60, 200, 200); }

    public static LoginTrafficPolicy from(Environment env) {
        var d = defaults();
        return new LoginTrafficPolicy(value(env,"http-read-ip-per-minute",d.httpReadIpPerMinute),
                value(env,"http-write-ip-per-minute",d.httpWriteIpPerMinute),
                value(env,"sms-callback-ip-per-minute",d.smsCallbackIpPerMinute),
                value(env,"send-ip-per-minute",d.sendIpPerMinute),
                value(env,"verify-ip-per-minute",d.verifyIpPerMinute),
                value(env,"send-global-per-minute",d.sendGlobalPerMinute),
                value(env,"send-global-per-hour",d.sendGlobalPerHour),
                value(env,"send-global-per-day",d.sendGlobalPerDay));
    }

    private static int value(Environment env, String key, int fallback) {
        return env.getProperty("qingfeng.auth.rate-limit." + key, Integer.class, fallback);
    }
}
