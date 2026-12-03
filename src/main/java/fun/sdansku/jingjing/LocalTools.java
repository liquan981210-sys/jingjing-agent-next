package fun.sdansku.jingjing;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

/** Bounded, side-effect-free local tools. No network, storage, or logging. */
final class LocalTools {
    private static final MathContext MATH = new MathContext(34, RoundingMode.HALF_EVEN);
    private static final int MAX_EXPRESSION_CHARS = 1024;
    private static final int MAX_DEPTH = 64;
    private static final int MAX_OPERATIONS = 256;

    private LocalTools() {}

    /** Decimal arithmetic; division rounds to 34 significant digits, half even. */
    static String calculate(String expression) {
        if (expression == null || expression.length() > MAX_EXPRESSION_CHARS
                || expression.trim().isEmpty()) {
            throw new IllegalArgumentException("Invalid expression.");
        }
        try {
            Parser parser = new Parser(expression);
            BigDecimal value = parser.sum();
            parser.whitespace();
            if (parser.position != expression.length()) {
                throw invalidExpression();
            }
            return value.signum() == 0 ? "0" : value.stripTrailingZeros().toPlainString();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("Arithmetic error or numeric limit exceeded.");
        }
    }

    /** Requires an explicit IANA zone or fixed UTC offset; never guesses a zone. */
    static String currentTime(String timezone) {
        if (timezone == null || timezone.length() > 100 || timezone.trim().isEmpty()
                || !timezone.equals(timezone.trim())) {
            throw new IllegalArgumentException("Invalid timezone.");
        }
        try {
            return ZonedDateTime.now(ZoneId.of(timezone))
                    .format(DateTimeFormatter.ISO_ZONED_DATE_TIME);
        } catch (DateTimeException e) {
            throw new IllegalArgumentException("Invalid timezone.");
        }
    }

    private static IllegalArgumentException invalidExpression() {
        return new IllegalArgumentException("Invalid expression or complexity limit exceeded.");
    }

    private static final class Parser {
        private final String text;
        private int position;
        private int depth;
        private int operations;

        Parser(String text) { this.text = text; }

        BigDecimal sum() {
            BigDecimal value = product();
            while (true) {
                if (take('+')) { operation(); value = bounded(value.add(product(), MATH)); }
                else if (take('-')) { operation(); value = bounded(value.subtract(product(), MATH)); }
                else { return value; }
            }
        }

        private BigDecimal product() {
            BigDecimal value = unary();
            while (true) {
                if (take('*')) { operation(); value = bounded(value.multiply(unary(), MATH)); }
                else if (take('/')) { operation(); value = bounded(value.divide(unary(), MATH)); }
                else if (take('%')) { operation(); value = bounded(value.remainder(unary(), MATH)); }
                else { return value; }
            }
        }

        private BigDecimal unary() {
            if (++depth > MAX_DEPTH) { throw invalidExpression(); }
            try {
                if (take('+')) { operation(); return unary(); }
                if (take('-')) { operation(); return unary().negate(); }
                if (take('(')) {
                    BigDecimal value = sum();
                    if (!take(')')) { throw invalidExpression(); }
                    return value;
                }
                return number();
            } finally {
                depth--;
            }
        }

        private BigDecimal number() {
            whitespace();
            int start = position;
            int digits = digits();
            if (position < text.length() && text.charAt(position) == '.') {
                position++;
                digits += digits();
            }
            if (digits == 0 || digits > 128) { throw invalidExpression(); }
            if (position < text.length()
                    && (text.charAt(position) == 'e' || text.charAt(position) == 'E')) {
                position++;
                if (position < text.length()
                        && (text.charAt(position) == '+' || text.charAt(position) == '-')) {
                    position++;
                }
                int exponentStart = position;
                int exponentDigits = digits();
                if (exponentDigits == 0 || exponentDigits > 3
                        || Integer.parseInt(text.substring(exponentStart, position)) > 128) {
                    throw invalidExpression();
                }
            }
            try {
                return bounded(new BigDecimal(text.substring(start, position), MATH));
            } catch (NumberFormatException e) {
                throw invalidExpression();
            }
        }

        private int digits() {
            int start = position;
            while (position < text.length() && text.charAt(position) >= '0'
                    && text.charAt(position) <= '9') { position++; }
            return position - start;
        }

        private boolean take(char c) {
            whitespace();
            if (position < text.length() && text.charAt(position) == c) {
                position++;
                return true;
            }
            return false;
        }

        private void whitespace() {
            while (position < text.length()) {
                char c = text.charAt(position);
                if (c != ' ' && c != '\t' && c != '\r' && c != '\n') { break; }
                position++;
            }
        }

        private void operation() {
            if (++operations > MAX_OPERATIONS) { throw invalidExpression(); }
        }

        private BigDecimal bounded(BigDecimal value) {
            if (value.scale() < -2048 || value.scale() > 2048) {
                throw invalidExpression();
            }
            return value;
        }
    }
}
