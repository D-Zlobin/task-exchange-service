package com.secreate.emulator.infrastructure;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
public class ConsoleSpaFallbackController {

    @GetMapping({
            "/{route:^(?!actuator$|management$|external-api$|assets$)[^.]+$}",
            "/{route:^(?!actuator$|management$|external-api$|assets$)[^.]+$}/{*path}"
    })
    public String forwardToConsole() {
        return "forward:/index.html";
    }
}
