package life.spf;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 用户敲错命令时看到什么，决定了这是不是能自己上手的产品。
 * 这里盯住三件事：说清用法、指对入口、别甩英文堆栈。
 */
class LifeTwinUsageTest {
    @Test void usagePointsAtTheCommandPeopleActuallyNeed() {
        String usage = LifeTwin.usage();
        assertTrue(usage.contains("workbench"), usage);
        assertTrue(usage.contains("agent-chat"), usage);
        assertTrue(usage.contains("qq listen"), usage);
    }

    @Test void usageIsChineseNotAnEnglishStackTrace() {
        String usage = LifeTwin.usage();
        assertTrue(usage.chars().anyMatch(c -> c >= 0x4E00 && c <= 0x9FFF), "用法说明应当是中文：" + usage);
        assertFalse(usage.contains("at life.spf"), "用法说明不该带堆栈：" + usage);
        assertFalse(usage.contains("Exception"), "用法说明不该带异常名：" + usage);
    }


    @Test void usageIsShortEnoughToRead() {
        // 一张用法表超过一屏就没人看了。
        assertTrue(LifeTwin.usage().lines().count() <= 14, LifeTwin.usage());
    }
}

