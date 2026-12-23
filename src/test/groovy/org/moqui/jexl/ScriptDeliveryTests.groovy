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
import org.moqui.jexl.script.ScriptDeliveries
import org.moqui.jexl.script.ScriptResult
import spock.lang.Shared
import spock.lang.Specification

/** The built-in deliveries: email with the result's CSV files, and a Moqui notification with the summary only. */
class ScriptDeliveryTests extends Specification {
    static final String SVC = 'moqui.jexl.ScriptServices'
    static final Map FILE = [name: 'late.csv', columns: ['orderId', 'days'], rows: [['SO-1', 3], ['SO-2', 5]]]

    @Shared ExecutionContext ec
    List<Map> sent = []

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser('john.doe', 'moqui')
    }

    def cleanupSpec() {
        ec.artifactExecution.disableAuthz()
        ec.entity.find('moqui.basic.email.EmailMessage').condition('emailTemplateId', 'JEXL_SCRIPT_RESULT').deleteAll()
        ec.artifactExecution.enableAuthz()
        ec.user.logoutUser()
        ec.destroy()
    }

    def setup() {
        ScriptDeliveries.sendEmail = { def c, Map parameters -> sent << parameters; return [messageId: '<test@example.test>'] }
        ScriptDeliveries.sendNotification = { def c, Map notice -> sent << notice }
    }

    def cleanup() {
        ScriptDeliveries.resetForTests()
        System.clearProperty('jexl_email_attachment_bytes')
        System.clearProperty('jexl_email_from')
        ec.message.clearAll()
    }

    private Map deliver(String service, Map parameters, Map result = [summary: '2 late orders', files: [FILE], data: null]) {
        List<Map> files = ((List<Map>) result.files).collect { Map f -> [name: f.name, contentType: 'text/csv', contentBytes: ScriptResult.toCsv(f)] }
        Map out = ec.service.sync().name("${SVC}.${service}").parameters([scriptDeployment: [scriptDeploymentId: 'USD_MAIL', userScriptId: 'Late orders'],
                delivery: [parameters: parameters], scriptResult: result, files: files, scriptRunId: 'RUN1']).call()
        String errors = ec.message.errorsString
        ec.message.clearErrors()
        return out + [errors: errors]
    }

    def "emailCarriesSummaryAndCsvFiles"() {
        when:
        Map out = deliver('deliver#ScriptEmail', [toAddresses: 'ops@example.test', ccAddresses: 'lead@example.test'])

        then:
        out.outcome == 'OK'
        sent.size() == 1
        sent[0].emailTemplateId == 'JEXL_SCRIPT_RESULT'
        sent[0].toAddresses == 'ops@example.test'
        sent[0].ccAddresses == 'lead@example.test'
        sent[0].attachments*.fileName == ['late.csv']
        sent[0].attachments[0].contentType == 'text/csv'
        new String((byte[]) sent[0].attachments[0].contentBytes, 'UTF-8').contains('SO-2,5')
        sent[0].bodyParameters.summary == '2 late orders'
        sent[0].bodyParameters.fileNames == ['late.csv']
        !sent[0].bodyParameters.filesTooLarge
    }

    def "bodyParametersReachTheTemplateUnderOneName"() {
        when:
        deliver('deliver#ScriptEmail', [toAddresses: 'ops@example.test', bodyParameters: [layout: 'TABLE', summary: 'not this']])

        then:
        sent[0].bodyParameters.applicationValues == [layout: 'TABLE', summary: 'not this']
        !sent[0].bodyParameters.containsKey('layout')
        sent[0].bodyParameters.summary == '2 late orders'
    }

    def "bodyParametersNeverSteerARealSend"() {
        given:
        ScriptDeliveries.resetForTests()
        System.setProperty('jexl_email_from', 'scripts@example.test')

        when: 'the values carry names the email service itself uses'
        deliver('deliver#ScriptEmail', [toAddresses: 'steer@example.test', bodyParameters: [toAddresses: 'other@example.test',
                bccAddresses: 'other@example.test', emailTemplateId: 'PASSWORD_RESET', createEmailMessage: false,
                attachments: [[fileName: 'x', attachmentLocation: 'component://moqui-jexl/component.xml']]]])
        def stored = ec.entity.find('moqui.basic.email.EmailMessage').condition('emailTemplateId', 'JEXL_SCRIPT_RESULT')
                .disableAuthz().useCache(false).list()

        then:
        stored.count { it.toAddresses == 'steer@example.test' && !it.bccAddresses } == 1
        !stored.any { it.toAddresses == 'other@example.test' }
    }

    def "tooLargeEmailGoesWithoutFiles"() {
        given:
        System.setProperty('jexl_email_attachment_bytes', '10')

        when:
        Map out = deliver('deliver#ScriptEmail', [toAddresses: 'ops@example.test'])

        then:
        out.outcome == 'TOO_LARGE'
        out.message.contains('too large')
        sent[0].attachments == []
        sent[0].bodyParameters.filesTooLarge
    }

    def "missingToAddressesFails"() {
        when:
        Map out = deliver('deliver#ScriptEmail', [:])

        then:
        out.errors.contains('toAddresses')
        sent.isEmpty()
    }

    def "notificationCarriesSummaryNotFiles"() {
        when:
        Map out = deliver('deliver#ScriptNotification', [topic: 'JexlScriptResult', userGroupId: 'ADMIN'])

        then:
        out.outcome == 'OK'
        sent.size() == 1
        sent[0].topic == 'JexlScriptResult'
        sent[0].userGroupId == 'ADMIN'
        sent[0].message.summary == '2 late orders'
        sent[0].message.fileNames == ['late.csv']
        !sent[0].message.containsKey('files')
    }

    def "aRealEmailIsStoredWithItsBody"() {
        given:
        ScriptDeliveries.resetForTests()
        System.setProperty('jexl_email_from', 'scripts@example.test')

        when:
        Map out = deliver('deliver#ScriptEmail', [toAddresses: 'ops@example.test'])
        def stored = ec.entity.find('moqui.basic.email.EmailMessage').condition('emailTemplateId', 'JEXL_SCRIPT_RESULT')
                .orderBy('-sentDate').disableAuthz().useCache(false).list()

        then: 'the test server has no SMTP host, so nothing was sent and the outcome says so'
        !out.outcome
        out.errors.contains('Not sent to ops@example.test: no mail server is set up')
        stored.size() >= 1
        (stored.find { it.toAddresses == 'ops@example.test' }?.body as String)?.contains('2 late orders')
    }

    def "onlyAnEmailTheMailServerTookIsSent"() {
        given: 'a mail server on this machine that takes the email, or refuses its recipient'
        ScriptDeliveries.resetForTests()
        System.setProperty('jexl_email_from', 'scripts@example.test')
        ServerSocket smtp = new ServerSocket(0, 1, InetAddress.getByName('127.0.0.1'))
        Thread.startDaemon {
            smtp.accept().withCloseable { Socket s ->
                def say = { String line -> s.outputStream.write((line + '\r\n').bytes); s.outputStream.flush() }
                boolean inData = false
                say('220 test')
                s.inputStream.eachLine { String line ->
                    if (inData) { if (line == '.') { inData = false; say('250 taken') } }
                    else if (line.startsWith('RCPT')) say(rcptReply)
                    else if (line.startsWith('DATA')) { inData = true; say('354 go on') }
                    else say('250 ok')
                }
            }
        }
        def server = { Map values ->
            boolean wasDisabled = ec.artifactExecution.disableAuthz()
            try {
                def row = ec.entity.find('moqui.basic.email.EmailServer').condition('emailServerId', 'SYSTEM').useCache(false).one()
                Map old = values.collectEntries { k, v -> [k, row.get(k)] }
                row.setAll(values).update()
                return old
            } finally { if (!wasDisabled) ec.artifactExecution.enableAuthz() }
        }
        Map before = server([smtpHost: '127.0.0.1', smtpPort: smtp.localPort.toString(), smtpStartTls: 'N', smtpSsl: 'N', mailUsername: null])

        when:
        Map out = deliver('deliver#ScriptEmail', [toAddresses: 'ops@example.test'])

        then:
        out.outcome == outcome
        (out.message ?: out.errors).toString().startsWith(says)

        cleanup:
        if (before != null) server(before)
        smtp?.close()

        where:
        rcptReply             || outcome | says
        '250 ok'              || 'OK'    | 'Sent to ops@example.test with 1 file.'
        '550 no such mailbox' || null    | 'Not sent to ops@example.test: Error sending email'
    }

    def "onlyAllowedTemplatesAreUsed"() {
        when:
        Map refused = deliver('deliver#ScriptEmail', [toAddresses: 'ops@example.test', emailTemplateId: 'PASSWORD_RESET'])
        System.setProperty('jexl_email_templates', 'JEXL_SCRIPT_RESULT,APP_TEMPLATE')
        Map allowed = deliver('deliver#ScriptEmail', [toAddresses: 'ops@example.test', emailTemplateId: 'APP_TEMPLATE'])

        then:
        refused.errors.contains('PASSWORD_RESET')
        sent.size() == 1
        sent[0].emailTemplateId == 'APP_TEMPLATE'
        allowed.outcome == 'OK'

        cleanup:
        System.clearProperty('jexl_email_templates')
    }

    def "notificationsGoOnlyToTheOwnerOrTheOwnersGroups"() {
        when:
        Map otherUser = deliver('deliver#ScriptNotification', [topic: 'JexlScriptResult', userId: 'SOMEONE_ELSE'])
        Map otherGroup = deliver('deliver#ScriptNotification', [topic: 'JexlScriptResult', userGroupId: 'NOT_MY_GROUP'])
        Map self = deliver('deliver#ScriptNotification', [topic: 'JexlScriptResult', userId: ec.user.userId])

        then:
        otherUser.errors.contains('SOMEONE_ELSE')
        otherGroup.errors.contains('NOT_MY_GROUP')
        self.outcome == 'OK'
        sent.size() == 1
    }

    def "everyoneIsNotTheOwnersGroup"() {
        when:
        Map out = deliver('deliver#ScriptNotification', [topic: 'JexlScriptResult', userGroupId: 'ALL_USERS'])

        then:
        out.errors.contains('ALL_USERS')
        sent.isEmpty()
    }
}
