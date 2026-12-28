/*
 * This software is in the public domain under CC0 1.0 Universal plus a
 * Grant of Patent License.
 *
 * To the extent possible under law, the author(s) have dedicated all
 * copyright and related and neighboring rights to this software to the
 * public domain worldwide. This software is distributed without any
 * warranty.
 *
 * You should have received a copy of the CC0 Public Domain Dedication
 * along with this software (see the LICENSE.md file). If not, see
 * <http://creativecommons.org/publicdomain/zero/1.0/>.
 */
package org.moqui.jexl.script

import groovy.transform.CompileStatic
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityCondition

import java.math.RoundingMode
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Conditions in a read spec: {field, op, value}, combined with {and: [...]} / {or: [...]}, nested at most 8 deep. The
 * operators are exactly Moqui's EntityCondition operators, so the entity source turns a condition into an
 * EntityCondition one to one, and a source that reads something else matches records in memory with the same meaning
 * (matches), groups them (group) and orders them (order).
 */
@CompileStatic
class ReadConditions {
    static final List<String> OPS = ['equals', 'not-equals', 'less', 'greater', 'less-equals', 'greater-equals', 'in',
                                     'not-in', 'between', 'like', 'not-like', 'is-null', 'is-not-null'].asImmutable()
    static final int MAX_DEPTH = 8
    static final int MAX_IN_VALUES = 1_000

    static void validate(Map where) { validate(where, 0) }

    private static void validate(Map where, int depth) {
        if (depth >= MAX_DEPTH) throw new ReadSpec.Invalid("Conditions nest at most ${MAX_DEPTH} levels deep.".toString())
        if (where.containsKey('and') || where.containsKey('or')) {
            Object list = where.containsKey('and') ? where.get('and') : where.get('or')
            if (!(list instanceof List) || ((List) list).isEmpty()) throw new ReadSpec.Invalid('and / or take a non-empty list of conditions.')
            for (Object item : (List) list) {
                if (!(item instanceof Map)) throw new ReadSpec.Invalid('Each condition is a map.')
                validate((Map) item, depth + 1)
            }
            return
        }
        String field = where.get('field')?.toString()
        if (!field) throw new ReadSpec.Invalid('A condition needs a field.')
        String op = where.get('op')?.toString()
        if (!OPS.contains(op)) throw new ReadSpec.Invalid("Condition operator '${op}' is not one of ${OPS.join(', ')}.".toString())
        Object value = where.get('value')
        switch (op) {
            case 'is-null': case 'is-not-null': return
            case 'in': case 'not-in':
                if (!(value instanceof List)) throw new ReadSpec.Invalid("${op} takes a list of values.".toString())
                if (((List) value).size() > MAX_IN_VALUES) throw new ReadSpec.Invalid("${op} takes at most ${MAX_IN_VALUES} values.".toString())
                ((List) value).each { Object v -> scalar(v, field) }
                return
            case 'between':
                if (!(value instanceof List) || ((List) value).size() != 2) throw new ReadSpec.Invalid('between takes a list of two values.')
                ((List) value).each { Object v -> scalar(v, field) }
                return
            default:
                scalar(value, field)
        }
    }

    private static void scalar(Object value, String field) {
        if (!(value == null || value instanceof CharSequence || value instanceof Number || value instanceof Boolean)) {
            throw new ReadSpec.Invalid("The value compared with ${field} must be text, a number or true/false.".toString())
        }
    }

    /** The same condition as a Moqui EntityCondition. */
    static EntityCondition toEntityCondition(ExecutionContext ec, Map where) {
        def factory = ec.entity.conditionFactory
        if (where.containsKey('and') || where.containsKey('or')) {
            boolean and = where.containsKey('and')
            List<EntityCondition> parts = ((List) where.get(and ? 'and' : 'or')).collect { Object item -> toEntityCondition(ec, (Map) item) }
            return factory.makeCondition(parts, and ? EntityCondition.JoinOperator.AND : EntityCondition.JoinOperator.OR)
        }
        String field = where.get('field').toString()
        String op = where.get('op').toString()
        EntityCondition.ComparisonOperator operator = factory.comparisonOperatorFromEnumId(enumIdOf(op))
        Object value = where.get('value')
        if (op == 'is-null') return factory.makeCondition(field, EntityCondition.ComparisonOperator.EQUALS, null)
        if (op == 'is-not-null') return factory.makeCondition(field, EntityCondition.ComparisonOperator.NOT_EQUAL, null)
        return factory.makeCondition(field, operator, value)
    }

    private static String enumIdOf(String op) {
        switch (op) {
            case 'equals': return 'ENTCO_EQUALS'
            case 'not-equals': return 'ENTCO_NOT_EQUAL'
            case 'less': return 'ENTCO_LESS'
            case 'greater': return 'ENTCO_GREATER'
            case 'less-equals': return 'ENTCO_LESS_EQ'
            case 'greater-equals': return 'ENTCO_GREATER_EQ'
            case 'in': return 'ENTCO_IN'
            case 'not-in': return 'ENTCO_NOT_IN'
            case 'between': return 'ENTCO_BETWEEN'
            case 'like': return 'ENTCO_LIKE'
            case 'not-like': return 'ENTCO_NOT_LIKE'
            default: return 'ENTCO_EQUALS'
        }
    }

    /** The window as a condition: field on or after the start of the day lastDays before runDate, in timeZone. */
    static Map windowCondition(Map window, Timestamp runDate, String timeZone) {
        ZoneId zone = timeZone ? ZoneId.of(timeZone) : ZoneId.systemDefault()
        LocalDate from = runDate.toInstant().atZone(zone).toLocalDate().minusDays((window.get('lastDays') as Number).longValue())
        return [field: window.get('field'), op: 'greater-equals', value: Timestamp.from(from.atStartOfDay(zone).toInstant())] as Map
    }

    /** Whether a record (a map of field to value) meets the condition, with the entity source's meaning. */
    static boolean matches(Map where, Map record) {
        if (where.containsKey('and')) return ((List) where.get('and')).every { Object c -> matches((Map) c, record) }
        if (where.containsKey('or')) return ((List) where.get('or')).any { Object c -> matches((Map) c, record) }
        Object actual = record.get(where.get('field'))
        Object value = where.get('value')
        switch (where.get('op')?.toString()) {
            case 'is-null': return actual == null
            case 'is-not-null': return actual != null
        }
        if (actual == null) return where.get('op') == 'not-equals' ? value != null : (where.get('op') == 'not-in')
        switch (where.get('op')?.toString()) {
            case 'equals': return compare(actual, value) == 0
            case 'not-equals': return compare(actual, value) != 0
            case 'less': return compare(actual, value) < 0
            case 'greater': return compare(actual, value) > 0
            case 'less-equals': return compare(actual, value) <= 0
            case 'greater-equals': return compare(actual, value) >= 0
            case 'in': return ((List) value).any { Object v -> compare(actual, v) == 0 }
            case 'not-in': return !((List) value).any { Object v -> compare(actual, v) == 0 }
            case 'between': return compare(actual, ((List) value)[0]) >= 0 && compare(actual, ((List) value)[1]) <= 0
            case 'like': return likeMatches(value?.toString() ?: '', actual.toString())
            case 'not-like': return !likeMatches(value?.toString() ?: '', actual.toString())
            default: return false
        }
    }

    /** Numbers as numbers (text that is a number too), dates as instants (ISO text too), everything else as text. */
    static int compare(Object a, Object b) {
        if (b == null) return a == null ? 0 : 1
        BigDecimal na = number(a), nb = number(b)
        if (na != null && nb != null) return na <=> nb
        Instant ia = instant(a), ib = instant(b)
        if (ia != null && ib != null && (a instanceof Date || b instanceof Date)) return ia <=> ib
        return a.toString() <=> b.toString()
    }

    private static BigDecimal number(Object v) {
        if (v instanceof BigDecimal) return (BigDecimal) v
        // NaN and infinity have no BigDecimal
        if (v instanceof Double || v instanceof Float) return Double.isFinite(((Number) v).doubleValue()) ? new BigDecimal(v.toString()) : null
        if (v instanceof Number) return new BigDecimal(v.toString())
        if (v instanceof CharSequence) {
            String s = v.toString().trim()
            if (s.length() > 0 && s.length() <= 40 && s ==~ /-?\d+(\.\d+)?/) return new BigDecimal(s)
        }
        return null
    }

    private static Instant instant(Object v) {
        // NOTE: a java.sql.Date or Time has no toInstant, it throws
        if (v instanceof java.sql.Date || v instanceof java.sql.Time) return Instant.ofEpochMilli(((Date) v).time)
        if (v instanceof Date) return ((Date) v).toInstant()
        if (!(v instanceof CharSequence)) return null
        String s = v.toString().trim()
        // a date starts with a digit, and a failed parse is slow
        if (!s || !Character.isDigit(s.charAt(0))) return null
        try {
            if (s.length() == 10) return LocalDate.parse(s).atStartOfDay(ZoneId.systemDefault()).toInstant()
            // a - past the date's own two is an offset behind UTC
            if (s.endsWith('Z') || s.contains('+') || s.lastIndexOf('-') > 7) return Instant.parse(s)
            return LocalDateTime.parse(s.replace(' ', 'T')).atZone(ZoneId.systemDefault()).toInstant()
        } catch (Exception ignored) {
            return null
        }
    }

    /**
     * SQL LIKE (% any run, _ one character, case-sensitive) in linear time: greedy two-pointer matching that returns to
     * the last % instead of backtracking, so no pattern can make a match slow.
     */
    static boolean likeMatches(String pattern, String text) {
        int p = 0, t = 0, star = -1, mark = 0
        while (t < text.length()) {
            if (p < pattern.length() && (pattern.charAt(p) == ('_' as char) || (pattern.charAt(p) != ('%' as char) && pattern.charAt(p) == text.charAt(t)))) {
                p++; t++
            } else if (p < pattern.length() && pattern.charAt(p) == ('%' as char)) {
                star = p++; mark = t
            } else if (star >= 0) {
                p = star + 1; t = ++mark
            } else {
                return false
            }
        }
        while (p < pattern.length() && pattern.charAt(p) == ('%' as char)) p++
        return p == pattern.length()
    }

    /**
     * A value's place in the order: numbers first (text that is a number too; NaN and infinity after the others), then
     * dates (ISO text too), then text. An empty value has none: null, and blank text, as an uploaded file's empty cell is.
     * NOTE: compare cannot sort: 999 < 1001 as numbers but 1001 < 1001-A < 999 as text, so a sort by it may throw, and
     * the least of a column would depend on which row came first
     */
    static class Place implements Comparable<Place> {
        final Object value
        final int kind
        final Comparable key

        static Place of(Object value) {
            return value == null || (value instanceof CharSequence && value.toString().trim().isEmpty()) ? null : new Place(value)
        }

        private Place(Object value) {
            this.value = value
            BigDecimal n = number(value)
            Instant at = n == null ? instant(value) : null
            kind = n != null ? 0 : (value instanceof Number ? 1 : (at != null ? 2 : 3))
            key = n != null ? n : (at != null ? at : value.toString())
        }

        int compareTo(Place other) { kind != other.kind ? Integer.compare(kind, other.kind) : key.compareTo(other.key) }
    }

    /** In-memory group-by: one row per distinct groupBy values (first-seen order), with each measure under its as name. */
    static List<Map> group(List<Map> rows, List<String> groupBy, List<Map> measures) {
        GroupAccumulator groups = new GroupAccumulator(groupBy, measures)
        for (Map row : rows) groups.add(row)
        return groups.rows()
    }

    /**
     * Groups rows one at a time, so a source can stream any number of records while holding only one entry per group;
     * size() tells it when the groups pass its cap.
     */
    static class GroupAccumulator {
        final List<String> groupBy
        final List<Map> measures
        private final Map<List, Object[]> state = new LinkedHashMap<>()

        GroupAccumulator(List<String> groupBy, List<Map> measures) {
            this.groupBy = groupBy ?: []
            this.measures = measures ?: []
        }

        int size() { state.size() }

        void add(Map row) {
            List key = groupBy.collect { String f -> row.get(f) }
            Object[] slots = state.get(key)
            if (slots == null) {
                // per measure: [count, sum, least place, greatest place, numbers counted]
                slots = new Object[measures.size()]
                for (int i = 0; i < measures.size(); i++) slots[i] = [0L, BigDecimal.ZERO, null, null, 0L] as Object[]
                state.put(key, slots)
            }
            for (int i = 0; i < measures.size(); i++) {
                Object[] slot = (Object[]) slots[i]
                Map measure = measures[i]
                slot[0] = (Long) slot[0] + 1L
                if (measure.get('fn') == 'count') continue
                Place place = Place.of(row.get(measure.get('field')))
                if (place == null) continue
                if (slot[2] == null || place.compareTo((Place) slot[2]) < 0) slot[2] = place
                if (slot[3] == null || place.compareTo((Place) slot[3]) > 0) slot[3] = place
                if (place.key instanceof BigDecimal) { slot[1] = ((BigDecimal) slot[1]) + (BigDecimal) place.key; slot[4] = (Long) slot[4] + 1L }
            }
        }

        List<Map> rows() {
            List<Map> out = []
            for (Map.Entry<List, Object[]> entry : state.entrySet()) {
                Map row = new LinkedHashMap()
                groupBy.eachWithIndex { String f, int i -> row.put(f, entry.key[i]) }
                for (int i = 0; i < measures.size(); i++) {
                    Object[] slot = (Object[]) entry.value[i]
                    String fn = measures[i].get('fn')
                    Object value
                    if (fn == 'count') value = slot[0]
                    else if (fn == 'min') value = ((Place) slot[2])?.value
                    else if (fn == 'max') value = ((Place) slot[3])?.value
                    else if ((Long) slot[4] == 0L) value = null
                    else if (fn == 'sum') value = plain((BigDecimal) slot[1])
                    else value = plain(((BigDecimal) slot[1]).divide(new BigDecimal((Long) slot[4]), 10, RoundingMode.HALF_UP))
                    row.put(measures[i].get('as'), value)
                }
                out.add(row)
            }
            return out
        }
    }

    private static Object plain(BigDecimal value) {
        BigDecimal stripped = value.stripTrailingZeros()
        if (stripped.scale() <= 0 && stripped.abs() < new BigDecimal(Long.MAX_VALUE)) return stripped.longValueExact()
        return stripped
    }

    /** In-memory order: field names, each led by - for descending; numbers, then dates, then text; empty values last (see Place). */
    static List<Map> order(List<Map> rows, List<String> orderBy) {
        if (!orderBy) return rows
        List<Boolean> descending = orderBy.collect { String entry -> entry.startsWith('-') }
        List<String> fields = orderBy.collect { String entry -> entry.startsWith('-') ? entry.substring(1) : entry }
        // each value's place is worked out once: to try text as a number and as a date is slow
        List<Tuple2<Map, List<Place>>> placed = rows.collect { Map row ->
            new Tuple2<Map, List<Place>>(row, fields.collect { String f -> Place.of(row.get(f)) })
        }
        placed.sort { Tuple2<Map, List<Place>> a, Tuple2<Map, List<Place>> b ->
            for (int i = 0; i < fields.size(); i++) {
                Place x = a.v2.get(i), y = b.v2.get(i)
                int c = x == null ? (y == null ? 0 : 1) : (y == null ? -1 : (descending.get(i) ? y.compareTo(x) : x.compareTo(y)))
                if (c != 0) return c
            }
            return 0
        }
        return placed.collect { Tuple2<Map, List<Place>> p -> p.v1 }
    }
}
