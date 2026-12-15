package com.lottomagic.lotto.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

public record FortuneRequest(
        @NotNull @Size(min = 3, max = 3) List<@NotBlank String> selectedElementIds
) {}
