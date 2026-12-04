package demo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 一个最小的宿主应用，只为验证 LifeCore starter 能不能被真实 Spring Boot 应用装配起来。
 *
 * <p>应用本身不写任何 {@code @Bean}，全部依赖 starter 的自动装配。
 */
@SpringBootApplication
public class DemoApplication {

    public static void main(String[] args) {
        SpringApplication.run(DemoApplication.class, args);
    }
}
