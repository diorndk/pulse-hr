package com.pulsehr.payroll.domain;

import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import org.springframework.expression.Expression;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.SimpleEvaluationContext;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Sandboxed expression evaluator for tenant-defined custom payroll formulas
 * (e.g., {@code "workedDays * 50000"} or {@code "baseSalary * 0.10"}).
 *
 * <p>Security guardrails:
 * <ul>
 *   <li>Strict whitelist regex allows only alphanumeric identifiers, numbers, whitespace, and basic math operators.</li>
 *   <li>Uses Spring {@link SimpleEvaluationContext#forReadOnlyDataBinding()} — completely blocks
 *       {@code T(...)} type references, constructors ({@code new}), and arbitrary method invocation (zero RCE risk).</li>
 * </ul>
 */
@Component
public class SafeFormulaEvaluator {

    private static final int MAX_FORMULA_LENGTH = 128;
    private static final Pattern SAFE_MATH_PATTERN = Pattern.compile("^[a-zA-Z0-9_+\\-*/().\\s]+$");

    private final ExpressionParser parser = new SpelExpressionParser();

    public BigDecimal evaluate(String formula, Map<String, Object> variables) {
        if (formula == null || formula.isBlank()) {
            return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        }
        String trimmed = formula.trim();
        if (trimmed.length() > MAX_FORMULA_LENGTH || !SAFE_MATH_PATTERN.matcher(trimmed).matches()) {
            throw new BusinessRuleViolationException(
                    ErrorCode.INVALID_CUSTOM_FORMULA,
                    "Formula contains disallowed characters or exceeds max length: " + trimmed
            );
        }

        try {
            SimpleEvaluationContext context = SimpleEvaluationContext.forReadOnlyDataBinding().build();
            variables.forEach(context::setVariable);

            // Rewrite bare variable names into SpEL #var references for clean tenant UX
            String spelExpression = trimmed;
            for (String varName : variables.keySet()) {
                spelExpression = spelExpression.replaceAll("\\b" + Pattern.quote(varName) + "\\b", "#" + varName);
            }

            Expression expression = parser.parseExpression(spelExpression);
            Number result = expression.getValue(context, Number.class);
            if (result == null) {
                return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
            }
            return BigDecimal.valueOf(result.doubleValue()).setScale(2, RoundingMode.HALF_UP);
        } catch (BusinessRuleViolationException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BusinessRuleViolationException(
                    ErrorCode.INVALID_CUSTOM_FORMULA,
                    "Failed to evaluate custom payroll formula '" + trimmed + "': " + ex.getMessage()
            );
        }
    }
}
