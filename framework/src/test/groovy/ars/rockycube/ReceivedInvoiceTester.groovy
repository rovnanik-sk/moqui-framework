package ars.rockycube

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import spock.lang.Shared
import spock.lang.Specification

import java.security.MessageDigest

/**
 * The received e-invoices (decision 055): push of a version and its files, idempotence, the hash check, versions, the document as JSONB, and the outbox state.
 * The supplier match needs the mantle party entities, so the versions here carry no identifiers (the match is checked on a running stack).
 */
class ReceivedInvoiceTester extends Specification {
    private static final String SVC = 'ars.einvoice.ReceivedInvoiceServices.'

    @Shared ExecutionContext ec

    def setupSpec() {
        System.setProperty("moqui.conf", "conf/MoquiDevConf.xml")
        // a fresh in-memory database: the file database of runtime/db/h2 is a leftover of other runs
        System.setProperty("entity_ds_url", "jdbc:h2:mem:einvoice_test;DB_CLOSE_DELAY=-1;NON_KEYWORDS=VALUE")
        ec = Moqui.getExecutionContext()
        // the test database has no seed users: make one in the group the services allow, and log in as it without a password
        boolean was = ec.artifactExecution.disableAuthz()
        try {
            if (ec.entity.find('moqui.security.UserAccount').condition('userId', 'EINV_TEST').one() == null) {
                ec.entity.makeValue('moqui.security.UserAccount').setAll([userId: 'EINV_TEST', username: 'einv-test', userFullName: 'E-invoice test']).create()
            }
            if (ec.entity.find('moqui.security.UserGroup').condition('userGroupId', 'ADMIN').one() == null) {
                ec.entity.makeValue('moqui.security.UserGroup').setAll([userGroupId: 'ADMIN']).create()
            }
            if (ec.entity.find('moqui.security.UserGroupMember').condition([userGroupId: 'ADMIN', userId: 'EINV_TEST']).count() == 0) {
                ec.entity.makeValue('moqui.security.UserGroupMember').setAll([userGroupId: 'ADMIN', userId: 'EINV_TEST', fromDate: new java.sql.Timestamp(1000L)]).create()
            }
        } finally { if (!was) ec.artifactExecution.enableAuthz() }
        ec.user.internalLoginUser('einv-test')
        ec.artifactExecution.disableAuthz()      // the services check the group themselves; the artifact rights come from the seed data, which a test database does not have
    }

    def cleanupSpec() { ec.destroy() }

    private static String sha(byte[] b) { MessageDigest.getInstance('SHA-256').digest(b).encodeHex().toString() }
    private static byte[] XML = '<Invoice>ž</Invoice>'.getBytes('UTF-8')
    private static byte[] PDF = (1..2000).collect { (byte) (it % 251) } as byte[]

    private Map put(String id, String version, Map extra = [:]) {
        def m = [krosId: id, lastModified: version, documentType: '10', number: 'F-1', currency: 'EUR', payable: 123.45,
                 document: [lines: [[n: 1, text: 'one'], [n: 2, text: 'two']], vat: [rate: 20]],
                 files: [[name: 'inv.xml', sha256: sha(XML), size: XML.length, contentType: 'application/xml'],
                         [name: 'inv.pdf', sha256: sha(PDF), size: PDF.length, contentType: 'application/pdf']]] + extra
        return ec.service.sync().name(SVC + 'put#Version').parameters(m).call()
    }

    private Map file(String id, String version, String name, byte[] content) {
        return ec.service.sync().name(SVC + 'put#File').parameters([krosId: id, lastModified: version, name: name,
                contentBase64: Base64.encoder.encodeToString(content)]).call()
    }

    def "a version is incomplete until every announced file has arrived, then it is queued"() {
        when:
        def r = put('T1', '2026-12-01T10:00:00Z')
        then:
        r.created
        !r.complete
        r.eventType == 'InvoiceReceived'
        ec.entity.find('ars.rockycube.einvoice.ReceivedInvoice').condition([krosId: 'T1']).one().eventStatus == 'INCOMPLETE'

        when:
        def f1 = file('T1', '2026-12-01T10:00:00Z', 'inv.xml', XML)
        then:
        !f1.complete
        f1.sha256 == sha(XML)

        when:
        def f2 = file('T1', '2026-12-01T10:00:00Z', 'inv.pdf', PDF)
        def row = ec.entity.find('ars.rockycube.einvoice.ReceivedInvoice').condition([krosId: 'T1']).one()
        then:
        f2.complete
        row.eventStatus == 'PENDING'
        row.eventSeq != null
    }

    def "a file with another hash than announced is refused and stores nothing"() {
        given:
        put('T2', '2026-12-01T10:00:00Z')
        when:
        file('T2', '2026-12-01T10:00:00Z', 'inv.xml', 'something else'.getBytes('UTF-8'))
        then:
        ec.message.hasError()
        ec.entity.find('ars.rockycube.einvoice.ReceivedInvoiceFile').condition([krosId: 'T2', name: 'inv.xml']).one().receivedDate == null
        cleanup:
        ec.message.clearErrors()
    }

    def "pushing the same version again changes nothing"() {
        given:
        put('T3', '2026-12-01T10:00:00Z')
        file('T3', '2026-12-01T10:00:00Z', 'inv.xml', XML)
        file('T3', '2026-12-01T10:00:00Z', 'inv.pdf', PDF)
        when:
        def again = put('T3', '2026-12-01T10:00:00Z', [number: 'CHANGED'])
        then:
        !again.created
        again.complete
        ec.entity.find('ars.rockycube.einvoice.ReceivedInvoice').condition([krosId: 'T3']).one().number == 'F-1'
        ec.entity.find('ars.rockycube.einvoice.ReceivedInvoice').condition([krosId: 'T3']).count() == 1
    }

    def "a changed document keeps the earlier version and moves the current flag"() {
        when:
        put('T4', '2026-12-01T10:00:00Z')
        def second = put('T4', '2026-12-02T10:00:00Z', [number: 'F-1b'])
        def rows = ec.entity.find('ars.rockycube.einvoice.ReceivedInvoice').condition([krosId: 'T4']).orderBy('lastModified').list()
        then:
        second.eventType == 'InvoiceChanged'
        rows*.isCurrent == ['N', 'Y']
        rows*.eventType == ['InvoiceReceived', 'InvoiceChanged']
    }

    def "the document is read back with its lines and the files without their content"() {
        given:
        put('T5', '2026-12-01T10:00:00Z')
        file('T5', '2026-12-01T10:00:00Z', 'inv.xml', XML)
        file('T5', '2026-12-01T10:00:00Z', 'inv.pdf', PDF)
        when:
        def got = ec.service.sync().name(SVC + 'get#ReceivedInvoice').parameters([krosId: 'T5']).call()
        then:
        got.invoice.number == 'F-1'
        got.invoice.document.lines.size() == 2
        got.invoice.document.lines[1].text == 'two'
        got.files*.name == ['inv.pdf', 'inv.xml']
        got.files.every { it.sha256 && !it.containsKey('file') }
        got.versions.size() == 1
    }

    def "the catch-up list holds only complete versions in event order"() {
        given:
        put('T6', '2026-12-01T10:00:00Z')          // stays incomplete
        put('T7', '2026-12-01T10:00:00Z')
        file('T7', '2026-12-01T10:00:00Z', 'inv.xml', XML)
        file('T7', '2026-12-01T10:00:00Z', 'inv.pdf', PDF)
        when:
        def list = ec.service.sync().name(SVC + 'list#ReceivedInvoices').parameters([since: 0]).call().invoices
        then:
        list.any { it.krosId == 'T7' }
        !list.any { it.krosId == 'T6' }
        list*.eventSeq == list*.eventSeq.sort(false)
    }

    def "a replay queues a sent version again with a new number"() {
        given:
        put('T8', '2026-12-01T10:00:00Z')
        file('T8', '2026-12-01T10:00:00Z', 'inv.xml', XML)
        file('T8', '2026-12-01T10:00:00Z', 'inv.pdf', PDF)
        def r = ec.entity.find('ars.rockycube.einvoice.ReceivedInvoice').condition([krosId: 'T8']).forUpdate(true).one()
        r.eventStatus = 'SENT'; r.update()
        def before = r.eventSeq
        when:
        def q = ec.service.sync().name(SVC + 'replay#Events').parameters([krosId: 'T8']).call()
        def after = ec.entity.find('ars.rockycube.einvoice.ReceivedInvoice').condition([krosId: 'T8']).one()
        then:
        q.queued == 1
        after.eventStatus == 'PENDING'
        (after.eventSeq as Long) > (before as Long)
    }

    private Map stored(String id, String version, String name, byte[] content, String attachment = 'att-1', String doc = 'doc-1') {
        return ec.service.sync().name(SVC + 'mark#FileStored').parameters([krosId: id, lastModified: version, name: name, engineDocId: doc,
                engineAttachmentId: attachment, sha256: sha(content)]).call()
    }

    def "a file the engine holds is cleared here, with the hash checked first and the place remembered"() {
        given:
        put('T9', '2026-12-02T10:00:00Z')
        file('T9', '2026-12-02T10:00:00Z', 'inv.xml', XML)
        file('T9', '2026-12-02T10:00:00Z', 'inv.pdf', PDF)
        when: 'the engine reports another hash: nothing is cleared'
        ec.service.sync().name(SVC + 'mark#FileStored').parameters([krosId: 'T9', lastModified: '2026-12-02T10:00:00Z', name: 'inv.pdf', engineDocId: 'doc-9',
                engineAttachmentId: 'a-1', sha256: 'f' * 64]).call()
        def still = ec.entity.find('ars.rockycube.einvoice.ReceivedInvoiceFile').condition([krosId: 'T9', name: 'inv.pdf']).one()
        then:
        ec.message.hasError()
        still.file != null && still.engineAttachmentId == null
        when: 'the hash matches'
        ec.message.clearErrors()
        stored('T9', '2026-12-02T10:00:00Z', 'inv.pdf', PDF, 'a-1', 'doc-9')
        stored('T9', '2026-12-02T10:00:00Z', 'inv.pdf', PDF, 'a-1', 'doc-9')          // repeatable
        def done = ec.entity.find('ars.rockycube.einvoice.ReceivedInvoiceFile').condition([krosId: 'T9', name: 'inv.pdf']).one()
        def other = ec.entity.find('ars.rockycube.einvoice.ReceivedInvoiceFile').condition([krosId: 'T9', name: 'inv.xml']).one()
        def v = ec.entity.find('ars.rockycube.einvoice.ReceivedInvoice').condition([krosId: 'T9']).one()
        then:
        !ec.message.hasError()
        done.file == null && done.engineAttachmentId == 'a-1' && done.engineStoredDate != null && done.receivedDate != null && done.size == PDF.length
        other.file != null                                                    // only the file the engine confirmed
        v.engineDocId == 'doc-9'
        when: 'the same file is pushed again by the tool: it is not staged again'
        file('T9', '2026-12-02T10:00:00Z', 'inv.pdf', PDF)
        then:
        ec.entity.find('ars.rockycube.einvoice.ReceivedInvoiceFile').condition([krosId: 'T9', name: 'inv.pdf']).one().file == null
        when: 'another engine document for the same version is refused'
        ec.message.clearErrors()
        stored('T9', '2026-12-02T10:00:00Z', 'inv.xml', XML, 'a-2', 'doc-OTHER')
        then:
        ec.message.hasError()
        ec.message.clearErrors() == null || true
    }
}
