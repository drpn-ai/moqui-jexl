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
package org.moqui.jexl

import org.moqui.jexl.script.ReadConditions
import org.moqui.jexl.script.ReadSpec
import spock.lang.Specification
import spock.lang.Timeout
import spock.lang.Unroll

import java.sql.Timestamp
import java.time.Instant

/** The read spec (inputs a script reads before it runs) and its conditions, matched and grouped in memory. */
class ReadSpecTests extends Specification {
    static final String EXAMPLE = '''{ "inputs": [
        { "name": "orders", "source": "entity", "entityName": "mantle.order.OrderHeader",
          "fields": ["orderId", "statusId", "grandTotal", "placedDate"],
          "where": { "and": [ { "field": "statusId", "op": "in", "value": ["OrderApproved"] } ] },
          "window": { "field": "placedDate", "lastDays": 30 },
          "groupBy": ["statusId"], "measures": [ { "fn": "sum", "field": "grandTotal", "as": "total" }, { "fn": "count", "as": "n" } ],
          "orderBy": ["-total"] } ] }'''

    private static String why(String json) {
        try { ReadSpec.parse(json); return 'parsed' } catch (ReadSpec.Invalid e) { return e.message }
    }

    def "aValidSpecParses"() {
        when:
        ReadSpec spec = ReadSpec.parse(EXAMPLE)
        ReadSpec.Input input = spec.inputs[0]

        then:
        input.name == 'orders'
        input.source == 'entity'
        input.entityName == 'mantle.order.OrderHeader'
        input.fields == ['orderId', 'statusId', 'grandTotal', 'placedDate']
        input.window == [field: 'placedDate', lastDays: 30]
        input.groupBy == ['statusId']
        input.measures*.as == ['total', 'n']
        input.orderBy == ['-total']
        input.raw.entityName == 'mantle.order.OrderHeader'
    }

    def "anAppSourceKeepsItsOwnFields"() {
        expect:
        ReadSpec.parse('{"inputs":[{"name":"rows","source":"kept","datasetId":"D1","fields":["a"]}]}').inputs[0].raw.datasetId == 'D1'
    }

    def "badSpecsSayWhy"() {
        expect:
        why('{"inputs":' + (1..11).collect { "{\"name\":\"i${it}\",\"source\":\"entity\",\"entityName\":\"x.Y\",\"fields\":[\"a\"]}" }.toString() + '}').contains('at most 10')
        why('{"inputs":[{"name":"a","source":"entity","entityName":"x.Y","fields":["f"]},{"name":"a","source":"entity","entityName":"x.Y","fields":["f"]}]}').contains("'a' twice")
        why('{"inputs":[{"name":"a","source":"entity","entityName":"x.Y","fields":["f"],"where":{"field":"f","op":"regex","value":"x"}}]}').contains('regex')
        why('{"inputs":[{"name":"a","source":"entity","entityName":"x.Y","fields":["f"],"window":{"field":"f","lastDays":0}}]}').contains('lastDays')
        why('{"inputs":[{"name":"A b","source":"entity","entityName":"x.Y","fields":["f"]}]}').contains('name')
        why('{"inputs":[{"name":"a","source":"entity","fields":["f"]}]}').contains('entityName')
        why('{"inputs":[{"name":"a","source":"entity","entityName":"x.Y"}]}').contains('fields')
        why('{"inputs":[{"name":"a","source":"entity","entityName":"x.Y","measures":[{"fn":"sum","as":"t"}]}]}').contains('field')
        why('not json').contains('JSON')
    }

    def "onlyMeasuresNeedNoFields"() {
        expect:
        why('{"inputs":[{"name":"a","source":"entity","entityName":"x.Y","measures":[{"fn":"count","as":"n"}]}]}') == 'parsed'
    }

    @Unroll
    def "conditionsMatchInMemory #where on #record is #expected"() {
        expect:
        ReadConditions.matches(where, record) == expected

        where:
        where                                                       | record             || expected
        [field: 'a', op: 'equals', value: 1]                        | [a: 1]             || true
        [field: 'a', op: 'not-equals', value: 1]                    | [a: 2]             || true
        [field: 'a', op: 'less', value: 5]                          | [a: 4]             || true
        [field: 'a', op: 'greater-equals', value: 5]                | [a: 5]             || true
        [field: 'a', op: 'like', value: 'A%']                       | [a: 'Abc']         || true
        [field: 'a', op: 'like', value: 'A_c']                      | [a: 'Abc']         || true
        [field: 'a', op: 'like', value: 'a%']                       | [a: 'Abc']         || false
        [field: 'a', op: 'not-like', value: 'A%']                   | [a: 'Bc']          || true
        [field: 'a', op: 'between', value: [1, 5]]                  | [a: 5]             || true
        [field: 'a', op: 'in', value: ['x', 'y']]                   | [a: 'y']           || true
        [field: 'a', op: 'in', value: ['x']]                        | [a: null]          || false
        [field: 'a', op: 'not-in', value: ['x']]                    | [a: 'z']           || true
        [field: 'a', op: 'is-null']                                 | [:]                || true
        [field: 'a', op: 'is-not-null']                             | [a: 0]             || true
        [field: 'a', op: 'greater', value: 1]                       | [a: null]          || false
        [and: [[field: 'a', op: 'equals', value: 1], [or: [[field: 'b', op: 'equals', value: 2], [field: 'b', op: 'equals', value: 3]]]]] | [a: 1, b: 3] || true
        [and: [[field: 'a', op: 'equals', value: 1], [field: 'b', op: 'equals', value: 2]]] | [a: 1, b: 3] || false
        [field: 'a', op: 'equals', value: '10']                     | [a: 10]            || true
    }

    def "conditionsAreValidated"() {
        when:
        ReadConditions.validate([field: 'a', op: 'in', value: (1..1001).toList()])

        then:
        ReadSpec.Invalid e = thrown()
        e.message.contains('1000')
    }

    def "tooDeepIsRefused"() {
        given:
        Map where = [field: 'a', op: 'equals', value: 1]
        9.times { where = [and: [where]] }

        when:
        ReadConditions.validate(where)

        then:
        thrown(ReadSpec.Invalid)
    }

    def "groupSumsAndCounts"() {
        expect:
        ReadConditions.group([[s: 'A', t: 2], [s: 'A', t: 3], [s: 'B', t: 1]], ['s'],
                [[fn: 'sum', field: 't', as: 'total'], [fn: 'count', as: 'n']]) == [[s: 'A', total: 5, n: 2], [s: 'B', total: 1, n: 1]]
    }

    def "groupMinMaxAvg"() {
        expect:
        ReadConditions.group([[t: 2], [t: 4]], [], [[fn: 'min', field: 't', as: 'lo'], [fn: 'max', field: 't', as: 'hi'],
                [fn: 'avg', field: 't', as: 'mean']]) == [[lo: 2, hi: 4, mean: 3]]
    }

    private static List sorted(List values, String orderBy = 'v') {
        return ReadConditions.order(values.collect { [v: it] as Map }, [orderBy])*.v
    }

    // 999 < 1001 as numbers, 1001 < 1001-A and 1001-A < 999 as text: a sort by compare went in a circle
    def "aSortOverNumbersAndTextHasOneOrderAndNeverThrows"() {
        expect:
        ['999', 1001, '1001-A'].permutations().every { sorted(it) == ['999', 1001, '1001-A'] && sorted(it, '-v') == ['1001-A', 1001, '999'] }
        (1..200).every { int seed ->
            Random random = new Random(seed)
            List<String> names = (1..2000).collect { "${900 + random.nextInt(400)}${random.nextInt(3) == 0 ? '-A' : ''}".toString() }
            sorted(names) == sorted(names.shuffled(random))
        }
    }

    @Unroll
    def "#what sort #ordered"() {
        expect:
        ordered.permutations().every { sorted(it) == ordered && sorted(it, '-v') == ordered.reverse() }

        where:
        what                          | ordered
        'numbers and number text'     | ['-1', 2.5G, '9', 10]
        'dates'                       | [Timestamp.valueOf('2026-01-31 00:00:00'), Timestamp.valueOf('2026-02-01 09:00:00'), Timestamp.valueOf('2026-02-01 10:00:00')]
        'dates without a time'        | [java.sql.Date.valueOf('2026-01-31'), java.sql.Date.valueOf('2026-02-01')]
        'text'                        | ['10-A', 'B', 'a', 'b']
        'dates and date text'         | ['2026-02-01', '2026-02-01T09:00:00', Timestamp.valueOf('2026-02-01 10:00:00'), '2026-02-01 11:00:00']
        'numbers, then dates, then text' | [20270101, '2026-02-01', Timestamp.valueOf('2026-02-02 00:00:00'), '10 days', 'soon']
    }

    def "emptyValuesComeLastBothWays"() {
        expect:
        sorted([null, 'x', null, 3]) == [3, 'x', null, null]
        sorted([null, 'x', null, 3], '-v') == ['x', 3, null, null]
    }

    // an uploaded CSV holds '' for every empty cell
    @Unroll
    def "blankTextIsEmptyAmong#what"() {
        given:
        List<Map> measures = [[fn: 'min', field: 'v', as: 'lo'], [fn: 'max', field: 'v', as: 'hi']]

        expect:
        (ordered + ['', null, '  ']).permutations().every {
            sorted(it).take(3) == ordered && sorted(it, '-v').take(3) == ordered.reverse() &&
                    ReadConditions.group(it.collect { v -> [v: v] as Map }, [], measures) == [[lo: ordered[0], hi: ordered[2]]]
        }

        where:
        what      | ordered
        'Numbers' | [4, '5', 30]
        'Dates'   | ['2026-02-01', Timestamp.valueOf('2026-02-01 09:00:00'), '2026-02-02']
        'Text'    | ['a', 'b', 'c']
    }

    def "aColumnOfOnlyBlanksHasNoMinOrMax"() {
        given:
        List<Map> measures = ['min', 'max', 'sum', 'avg'].collect { [fn: it, field: 'v', as: it] as Map }

        expect:
        ReadConditions.group([[v: ''], [v: ' ']], [], measures) == ReadConditions.group([[v: null], [v: null]], [], measures)
        ReadConditions.group([[v: '']], [], measures)[0].min == null
    }

    def "dateTextWithAnyOffsetIsADate"() {
        given:
        List ordered = ['2026-02-01T10:00:00Z', '2026-02-01T09:00:00-05:00', '2026-02-01T20:30:00+05:30', 'soon']

        expect:
        ordered.permutations().every { sorted(it) == ordered }
        // 05:30 UTC is before 06:00 UTC, though its text comes after
        !ReadConditions.matches([field: 'd', op: 'greater-equals', value: Timestamp.from(Instant.parse('2026-02-01T06:00:00Z'))],
                [d: '2026-02-01T00:30:00-05:00'])
    }

    def "aNumberThatIsNotFiniteComesAfterTheOtherNumbers"() {
        given:
        List ordered = [-1, 7.5G, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY, Double.NaN, '2026-02-01', 'soon']

        expect:
        ordered.permutations().every { sorted(it)*.toString() == ordered*.toString() }
        sorted([Float.NaN])*.toString() == ['NaN']
    }

    def "aSecondFieldOrdersWhatTheFirstLeavesEqual"() {
        given:
        List<Map> rows = [[n: '7', d: '2026-02-01', id: 1], [n: 7, d: '2026-02-03', id: 2], [n: '7-A', d: null, id: 3], [n: 7.0G, d: null, id: 4]]

        expect:
        rows.permutations().every { ReadConditions.order(it, ['n', '-d'])*.id == [2, 1, 4, 3] }
        rows.permutations().every { ReadConditions.order(it, ['-n', 'd'])*.id == [3, 1, 2, 4] }
    }

    def "aSortReadsEachValueOnce"() {
        given:
        int read = 0
        List<Map> rows = (1..500).collect { int i -> [v: new Object() { String toString() { read++; "text ${(i * 37) % 500}" } }] as Map }

        when:
        ReadConditions.order(rows, ['v'])

        then:
        read == 500
    }

    def "minAndMaxOfAMixedColumnDoNotDependOnTheRowOrder"() {
        given:
        List<Map> measures = [[fn: 'min', field: 'v', as: 'lo'], [fn: 'max', field: 'v', as: 'hi'], [fn: 'sum', field: 'v', as: 'total'], [fn: 'avg', field: 'v', as: 'mean']]

        expect:
        ['999', 1001, '1001-A', null].permutations().every {
            ReadConditions.group(it.collect { v -> [v: v] as Map }, [], measures) == [[lo: '999', hi: '1001-A', total: 2000, mean: 1000]]
        }
        ReadConditions.group([[v: java.sql.Date.valueOf('2026-02-01')]], [], measures.take(2)) == [[lo: java.sql.Date.valueOf('2026-02-01'), hi: java.sql.Date.valueOf('2026-02-01')]]
    }

    @Timeout(2)
    def "likeMatchingIsLinear"() {
        expect:
        !ReadConditions.matches([field: 'a', op: 'like', value: '%a%a%a%a%a%a%a%a%a%a%a%a%b'], [a: 'a' * 20_000])
        ReadConditions.matches([field: 'a', op: 'like', value: '%a%a%b'], [a: 'xaxxaxxb'])
        ReadConditions.matches([field: 'a', op: 'like', value: 'a%'], [a: 'a'])
        !ReadConditions.matches([field: 'a', op: 'like', value: '_'], [a: ''])
        ReadConditions.matches([field: 'a', op: 'like', value: '%'], [a: ''])
        ReadConditions.matches([field: 'a', op: 'like', value: 'a.b'], [a: 'a.b'])
        !ReadConditions.matches([field: 'a', op: 'like', value: 'a.b'], [a: 'axb'])
    }
}
