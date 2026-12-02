package example;

import java.io.PrintStream;
import java.math.BigInteger;
import java.time.DateTimeException;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;

public final class DeliveryDate {

    private static final DateTimeFormatter FORMAT =
            DateTimeFormatter.ofPattern("uuuu-MM-dd").withResolverStyle(ResolverStyle.STRICT);

    private DeliveryDate() {
    }

    public static LocalDate add(LocalDate start, long workingDays) {
        // 5 рабочих дней вперёд = ровно 7 календарных дней
        if (workingDays == 0) {
            return start;
        }
        // Выходной старт приравниваем к предшествующей пятнице: счёт идёт от неё
        LocalDate base = start;
        if (base.getDayOfWeek() == DayOfWeek.SATURDAY) {
            base = base.minusDays(1);
        } else if (base.getDayOfWeek() == DayOfWeek.SUNDAY) {
            base = base.minusDays(2);
        }
        LocalDate date = base.plusDays(Math.multiplyExact(workingDays / 5, 7L));
        long left = workingDays % 5;
        while (left > 0) {
            date = date.plusDays(1);
            DayOfWeek d = date.getDayOfWeek();
            if (d != DayOfWeek.SATURDAY && d != DayOfWeek.SUNDAY) {
                left--;
            }
        }
        return date;
    }

    public static int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length != 2) {
            err.println("Ошибка: ожидается 2 аргумента: <YYYY-MM-DD> <рабочие дни>. Получено: " + args.length);
            return 2;
        }
        LocalDate start;
        if (!args[0].matches("\\d{4}-\\d{2}-\\d{2}")) {
            err.println("Ошибка: неверный формат даты '" + args[0] + "', ожидается YYYY-MM-DD");
            return 2;
        }
        try {
            start = LocalDate.parse(args[0], FORMAT);
        } catch (DateTimeParseException e) {
            err.println("Ошибка: несуществующая дата '" + args[0] + "'");
            return 2;
        }
        BigInteger days;
        try {
            days = new BigInteger(args[1]);
        } catch (NumberFormatException e) {
            err.println("Ошибка: срок должен быть целым числом, получено '" + args[1] + "'");
            return 2;
        }
        if (days.signum() < 0) {
            err.println("Ошибка: срок не может быть отрицательным: " + days);
            return 2;
        }
        try {
            out.println(add(start, days.longValueExact()));
        } catch (ArithmeticException | DateTimeException e) {
            err.println("Ошибка: срок слишком большой, результат выходит за допустимый диапазон дат: " + days);
            return 2;
        }
        return 0;
    }

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }
}
