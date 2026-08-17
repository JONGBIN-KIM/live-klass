package io.liveklass.enrollment.waitingroom.config;

import io.liveklass.enrollment.waitingroom.web.WaitingRoomAdmissionInterceptor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration(proxyBeanMethods = false)
public class WaitingRoomWebConfiguration implements WebMvcConfigurer {

    private final WaitingRoomAdmissionInterceptor admissionInterceptor;

    public WaitingRoomWebConfiguration(WaitingRoomAdmissionInterceptor admissionInterceptor) {
        this.admissionInterceptor = admissionInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(admissionInterceptor)
                .addPathPatterns("/api/v1/classes/{classId}")
                .order(-100);
    }
}
