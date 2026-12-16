package com.lottomagic.lotto.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.LocalDate;
import java.util.List;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record FortuneResponse(
        LocalDate date, List<String> selectedElementIds,
        int score, Grade grade, List<Integer> numbers, Integer messageSeed, String badgeId
) {
    public enum Grade { BASIC, COMMON, ADVANCED, RARE, HEROIC, SUPREME, LEGENDARY, HIDDEN }
}
