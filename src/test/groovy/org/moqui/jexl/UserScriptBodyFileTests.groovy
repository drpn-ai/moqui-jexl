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

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.moqui.jexl.script.ScriptBodyStore
import spock.lang.Shared
import spock.lang.Specification

/** A saved script's text lives in a versioned file (ScriptBodyStore), not the 4,095-character scriptBody column. */
class UserScriptBodyFileTests extends Specification {
    static final String SVC = 'moqui.jexl.ScriptServices'

    @Shared ExecutionContext ec

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        System.setProperty('jexl_hold_heap_percent', '101')
        System.setProperty('jexl_hold_cpu_percent', '101')
    }

    def cleanupSpec() {
        ec.artifactExecution.disableAuthz()
        ec.entity.find('jexl.script.UserScript').condition('userScriptId', 'like', 'USF_TEST_%').list().each { EntityValue s ->
            ScriptBodyStore.delete(ec, s)
            s.delete()
        }
        ec.artifactExecution.enableAuthz()
        ['jexl_hold_heap_percent', 'jexl_hold_cpu_percent'].each { System.clearProperty(it) }
        ec.user.logoutUser()
        ec.destroy()
    }

    def setup() { ec.artifactExecution.disableAuthz() }

    def cleanup() {
        ec.message.clearAll()
        ec.artifactExecution.enableAuthz()
    }

    Map call(String name, Map parameters) { ec.service.sync().name(name).parameters(parameters).call() }

    Map store(String id, String body) {
        Map out = call("${SVC}.store#UserScript", [userScriptId: id, scriptName: id, scriptBody: body])
        assert !ec.message.hasError(), ec.message.errorsString
        return out
    }

    EntityValue row(String id) { ec.entity.find('jexl.script.UserScript').condition('userScriptId', id).useCache(false).one() }

    long versions(String id) {
        EntityValue dbr = ec.entity.find('moqui.resource.DbResource').condition('filename', "${id}.jexl".toString()).useCache(false).one()
        return dbr == null ? 0 : ec.entity.find('moqui.resource.DbResourceFileHistory').condition('resourceId', dbr.resourceId).useCache(false).count()
    }

    /** a script far past the old 4,095-character column, as DAR-BE-458's 5,897-character report was */
    static String longScript(int lines) {
        StringBuilder b = new StringBuilder('var n = 0;\n')
        lines.times { int i -> b.append("// line ${i}: a comment long enough to pad the script well past the old column's size\nn = n + 1;\n") }
        return b.append('n').toString()
    }

    def "a script longer than the old column saves to its file, and runs from it"() {
        given:
        String body = longScript(80)
        assert body.length() > 4_095 * 1.5

        when:
        store('USF_TEST_LONG', body)
        EntityValue saved = row('USF_TEST_LONG')
        Map ran = call("${SVC}.run#UserScript", [userScriptId: 'USF_TEST_LONG', inputJson: '{}'])

        then:
        saved.scriptBody == null
        saved.scriptLocation == ScriptBodyStore.DEFAULT_BASE + '/USF_TEST_LONG.jexl'
        ScriptBodyStore.read(ec, saved) == body
        ran.ok
        ran.scriptResult == 80
    }

    def "a new script without an id gets one and its file"() {
        when:
        Map out = call("${SVC}.store#UserScript", [scriptName: 'USF_TEST_minted', scriptBody: '1 + 1'])
        EntityValue saved = row(out.userScriptId as String)
        // clean up under the test prefix's rule: this row's id is minted
        String text = ScriptBodyStore.read(ec, saved)
        ScriptBodyStore.delete(ec, saved); saved.delete()

        then:
        !ec.message.hasError()
        out.userScriptId
        saved.scriptLocation == ScriptBodyStore.locationFor(out.userScriptId as String)
        text == '1 + 1'
    }

    def "each change is a version; saving the same text again writes none"() {
        when:
        store('USF_TEST_VER', '1')
        long first = versions('USF_TEST_VER')
        store('USF_TEST_VER', '1')
        long same = versions('USF_TEST_VER')
        store('USF_TEST_VER', '2')
        long changed = versions('USF_TEST_VER')

        then:
        first == 1
        same == 1
        changed == 2
        ScriptBodyStore.read(ec, row('USF_TEST_VER')) == '2'
    }

    def "a row with no file still reads and runs from its column (seed data, saved before files)"() {
        given:
        ec.entity.makeValue('jexl.script.UserScript').setAll([userScriptId: 'USF_TEST_OLD', scriptName: 'old', scriptProfile: 'SCRIPT',
                scriptBody: '40 + 2', isActive: 'Y']).create()

        when:
        Map ran = call("${SVC}.run#UserScript", [userScriptId: 'USF_TEST_OLD', inputJson: '{}'])
        store('USF_TEST_OLD', '40 + 3')

        then: 'it runs from the column, and its next save moves it to a file'
        ran.scriptResult == 42
        row('USF_TEST_OLD').scriptBody == null
        ScriptBodyStore.read(ec, row('USF_TEST_OLD')) == '40 + 3'
    }

    def "a row naming a file outside the store is refused, never read"() {
        given:
        ec.entity.makeValue('jexl.script.UserScript').setAll([userScriptId: 'USF_TEST_AWAY', scriptName: 'away', scriptProfile: 'SCRIPT',
                scriptLocation: 'file:///etc/hosts', isActive: 'Y']).create()

        when:
        ScriptBodyStore.read(ec, row('USF_TEST_AWAY'))

        then:
        IllegalStateException e = thrown()
        e.message.contains('outside')
    }

    def "a script's file is missing: the read says so instead of running nothing"() {
        given:
        store('USF_TEST_GONE', '7')
        EntityValue saved = row('USF_TEST_GONE')
        ScriptBodyStore.delete(ec, saved)

        when:
        ScriptBodyStore.read(ec, saved)

        then:
        IllegalStateException e = thrown()
        e.message.contains('missing')
    }

    def "a caller cannot set the file through owner fields, nor an id that is a path"() {
        when:
        call("${SVC}.store#UserScript", [userScriptId: 'USF_TEST_OWN', scriptName: 'own', scriptBody: '1',
                ownerFields: [scriptLocation: 'file:///etc/hosts']])

        then:
        ec.message.hasError()
        row('USF_TEST_OWN') == null

        when:
        ScriptBodyStore.locationFor('../other')

        then:
        thrown(IllegalArgumentException)
    }
}
