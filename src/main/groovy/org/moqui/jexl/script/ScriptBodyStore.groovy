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

import org.moqui.context.ExecutionContext
import org.moqui.resource.ResourceReference
import org.moqui.util.SystemBinding

/**
 * Where a saved script's text lives: a file under a base location (property moqui.jexl.script.location, default
 * dbresource://jexl/scripts), one per script, so a script has no column-size cap and every save that changes it is a
 * version (a dbresource:// file keeps each one, with its date and user). UserScript.scriptLocation names the file; a row
 * without one (seed data, or saved before files) keeps its text in UserScript.scriptBody and is read from there.
 *
 * A location is only ever made here, from the script's id, and a read refuses one outside the base, so a row can never
 * point the store at another file. The store reads and writes as the system: whether the caller may see or change the
 * script is decided on the UserScript row before it gets here.
 */
class ScriptBodyStore {
    static final String LOCATION_PROPERTY = 'moqui.jexl.script.location'
    static final String DEFAULT_BASE = 'dbresource://jexl/scripts'

    static String base() {
        String configured = SystemBinding.getPropOrEnv(LOCATION_PROPERTY)?.trim()
        return (configured ?: DEFAULT_BASE).replaceAll('/+$', '')
    }

    static String locationFor(String userScriptId) {
        if (!userScriptId || !(userScriptId ==~ /[A-Za-z0-9_.-]+/) || userScriptId.startsWith('.')) {
            throw new IllegalArgumentException("A script id must be letters, digits, dots, dashes or underscores: '${userScriptId}'.")
        }
        return "${base()}/${userScriptId}.jexl".toString()
    }

    /** The script's text: its file when the row names one, else the row's scriptBody. */
    static String read(ExecutionContext ec, Map script) {
        if (script == null) return null
        String location = script.get('scriptLocation') as String
        if (!location) return script.get('scriptBody') as String
        if (!location.startsWith(base() + '/')) {
            throw new IllegalStateException("Script ${script.get('userScriptId')} names a file outside ${base()}: ${location}")
        }
        String text = asSystem(ec) { ResourceReference ref = ec.resource.getLocationReference(location); ref?.exists ? ref.getText() : null }
        if (text == null) throw new IllegalStateException("Script ${script.get('userScriptId')}'s file is missing: ${location}")
        return text
    }

    /** Puts the text in the script's file, a new version only when it changed, and returns the file's location. */
    static String write(ExecutionContext ec, String userScriptId, String body) {
        if (body == null || body.isEmpty()) throw new IllegalArgumentException("Script ${userScriptId} has no text to save.")
        String location = locationFor(userScriptId)
        asSystem(ec) {
            ResourceReference ref = ec.resource.getLocationReference(location)
            if (!(ref.exists && ref.getText() == body)) ref.putText(body)
        }
        return location
    }

    /** Removes the script's file and its versions, when it has one. */
    static void delete(ExecutionContext ec, Map script) {
        String location = script?.get('scriptLocation') as String
        if (!location || !location.startsWith(base() + '/')) return
        asSystem(ec) { ResourceReference ref = ec.resource.getLocationReference(location); if (ref?.exists) ref.delete() }
    }

    private static <T> T asSystem(ExecutionContext ec, Closure<T> work) {
        boolean wasDisabled = ec.artifactExecution.disableAuthz()
        try {
            return work.call()
        } finally {
            if (!wasDisabled) ec.artifactExecution.enableAuthz()
        }
    }
}
