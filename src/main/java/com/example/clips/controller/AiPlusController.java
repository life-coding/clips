package com.example.clips.controller;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;

@Controller
@RequestMapping("/aiplus")
public class AiPlusController {

    @GetMapping
    public String index() {
        return "aiplus";
    }

    @GetMapping("/log")
    public String logAnalysis() {
        return "aiplus";
    }

    @GetMapping("/report")
    public String integratedReport() {
        return "aiplus";
    }
}
