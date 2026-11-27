package ru.bank.risk;

import java.util.List;

/** Итог оценки риска. mlScore/modelVersion = null, если антифрод-модель не участвовала. */
public record RiskResult(Decision decision, List<String> reasons, Double mlScore, String modelVersion) {}
