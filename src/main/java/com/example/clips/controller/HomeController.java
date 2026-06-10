package com.example.clips.controller;

import java.time.LocalDate;
import java.util.List;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * 초기 화면을 담당하는 컨트롤러.
 *
 * <p>"/" 요청이 들어오면 모델에 데이터를 담아 FreeMarker 템플릿
 * ({@code templates/home.ftlh})을 렌더링한다.
 */
@Controller
public class HomeController {

    @GetMapping("/")
    public String home(Model model) {
        model.addAttribute("appName", "Clips");
        model.addAttribute("today", LocalDate.now().toString());
        model.addAttribute("clips", List.of(
                "FreeMarker 템플릿으로 렌더링된 첫 화면",
                "Spring Boot 4 + Java 25",
                "모델 데이터를 템플릿에 전달하는 예제"
        ));
        return "index"; 
    }
}
