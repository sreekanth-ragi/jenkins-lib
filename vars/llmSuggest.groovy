// vars/llmSuggest.groovy  (put this in the jenkins-lib shared library)
//
// Collects failure context from the cluster, sends the SAME prompt to two LLMs
// (local Ollama and Google Gemini) in parallel, and returns both structured
// suggestions so they can be compared. It never runs anything a model says:
// that is left to aiDeployer, after a human accepts.
//
// Requires: curl, kubectl and helm in the build container; the Credentials
// Binding plugin (withCredentials) and a Secret text credential `apikey_gemini`.
// No other plugins: JSON is parsed with JsonSlurperClassic.
//
// All files under .llm/ are written by `sh` (inside the build container), never
// by writeFile/writeJSON: on Kubernetes pod agents those run as the jnlp user,
// which cannot write into a directory `sh` created as root.

/**
 * cfg keys:
 *   namespace, release
 *   diagnostics   (String, from collectDiagnostics)
 *   error         (String, the Jenkins error message)
 *   ollamaUrl     (default http://ollama.jenkins.svc.cluster.local:11434)
 *   ollamaModel   (default qwen2.5-coder:7b; empty string skips Ollama)
 *   geminiModel   (default gemini-3.6-flash; empty string skips Gemini)
 *   geminiCredentialsId (default apikey_gemini)
 *   timeoutSec    (default 180)
 *   numCtx        (default 16384, Ollama context window)
 *
 * Returns [ollama: Map, gemini: Map]. Each Map has: provider, model, ok,
 * elapsedSec, root_cause, explanation, fix_commands (List<String>),
 * values_changes, retry_recommended, confidence, raw.
 */
def call(Map cfg) {
    String prompt = buildPrompt(cfg.namespace, cfg.release, cfg.error, redact(cfg.diagnostics ?: ''))
    sh 'set +x; mkdir -p .llm'

    String ollamaModel = cfg.containsKey('ollamaModel') ? (cfg.ollamaModel ?: '') : 'qwen2.5-coder:7b'
    String geminiModel = cfg.containsKey('geminiModel') ? (cfg.geminiModel ?: '') : 'gemini-3.6-flash'

    Map results = [:]
    // One failing provider never breaks the other: each branch catches everything.
    parallel(
        ollama: {
            results.ollama = timed('Ollama', ollamaModel) {
                ollamaModel ? askOllama(cfg, ollamaModel, prompt) : fallback('Ollama skipped (no model set).')
            }
        },
        gemini: {
            results.gemini = timed('Gemini', geminiModel) {
                geminiModel ? askGemini(cfg, geminiModel, prompt) : fallback('Gemini skipped (no model set).')
            }
        }
    )
    return results
}

// ---------------------------------------------------------------- providers

Map askOllama(Map cfg, String model, String prompt) {
    String url = (cfg.ollamaUrl ?: 'http://ollama.jenkins.svc.cluster.local:11434').replaceAll('/+$', '')
    def body = [
        model  : model,
        prompt : prompt,
        stream : false,
        format : 'json',
        options: [temperature: 0.2, num_ctx: ((cfg.numCtx ?: 16384) as int)]
    ]
    String respText
    withEnv(["LLM_URL=${url}/api/generate", "LLM_TIMEOUT=${cfg.timeoutSec ?: 180}",
             "LLM_REQ=${groovy.json.JsonOutput.toJson(body)}"]) {
        respText = sh(returnStdout: true, script: '''
            set +x +e
            printf '%s' "$LLM_REQ" > .llm/ollama-request.json
            code=$(curl -sS --max-time "$LLM_TIMEOUT" -o .llm/ollama-response.json -w '%{http_code}' \
                 -H 'Content-Type: application/json' --data @.llm/ollama-request.json "$LLM_URL" 2>.llm/ollama-curl.err)
            if [ "$code" = "200" ]; then cat .llm/ollama-response.json
            else echo "__LLM_FAILED__ http=$code $(head -c 300 .llm/ollama-response.json .llm/ollama-curl.err 2>/dev/null)"; fi
        ''').trim()
    }
    if (!respText || respText.startsWith('__LLM_FAILED__')) {
        return fallback("Ollama call failed (${respText ?: 'empty response'}). Check the Service and that '${model}' is pulled.")
    }
    Map resp = parseJson(respText)
    if (resp == null) { return fallback("Ollama returned non-JSON: ${respText.take(300)}") }
    return toSuggestion((resp.response ?: '').toString())
}

Map askGemini(Map cfg, String model, String prompt) {
    def body = [contents: [[role: 'user', parts: [[text: prompt]]]]]
    String respText
    try {
        withCredentials([string(credentialsId: cfg.geminiCredentialsId ?: 'apikey_gemini', variable: 'GEMINI_API_KEY')]) {
            withEnv(["LLM_URL=https://generativelanguage.googleapis.com/v1beta/models/${model}:generateContent",
                     "LLM_TIMEOUT=${cfg.timeoutSec ?: 180}",
                     "LLM_REQ=${groovy.json.JsonOutput.toJson(body)}"]) {
                // Single-quoted script: the key is expanded by the shell, never by
                // Groovy. It goes in a header file (printf is a builtin, so it never
                // shows up in `ps`), not the URL, and the file is deleted on exit.
                respText = sh(returnStdout: true, script: '''
                    set +x +e
                    hdr=.llm/.gemini-header
                    trap 'rm -f "$hdr"' EXIT
                    umask 077
                    printf 'x-goog-api-key: %s\\n' "$GEMINI_API_KEY" > "$hdr"
                    printf '%s' "$LLM_REQ" > .llm/gemini-request.json
                    code=$(curl -sS --max-time "$LLM_TIMEOUT" -o .llm/gemini-response.json -w '%{http_code}' \
                         -H 'Content-Type: application/json' -H @"$hdr" \
                         --data @.llm/gemini-request.json "$LLM_URL" 2>.llm/gemini-curl.err)
                    if [ "$code" = "200" ]; then cat .llm/gemini-response.json
                    else echo "__LLM_FAILED__ http=$code $(head -c 400 .llm/gemini-response.json .llm/gemini-curl.err 2>/dev/null)"; fi
                ''').trim()
            }
        }
    } catch (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException e) {
        throw e
    } catch (e) {
        return fallback("Gemini call failed before sending (is credential '${cfg.geminiCredentialsId ?: 'apikey_gemini'}' a Secret text?): ${e.message}")
    }
    if (!respText || respText.startsWith('__LLM_FAILED__')) {
        return fallback("Gemini call failed (${respText ?: 'empty response'}). Check the model name '${model}' and the API key.")
    }
    Map resp = parseJson(respText)
    if (resp == null) { return fallback("Gemini returned non-JSON: ${respText.take(300)}") }
    String text = geminiText(resp)
    if (!text) {
        return fallback("Gemini returned no text (finishReason/blockReason: ${geminiReason(resp)}).")
    }
    return toSuggestion(text)
}

// ---------------------------------------------------------------- prompt

String buildPrompt(String ns, String release, String error, String diagnostics) {
    return """You are a senior SRE helping debug a failed Helm deployment run by Jenkins on Kubernetes.

Release: ${release}
Namespace: ${ns}
Jenkins error: ${error}

Diagnostics (helm output, helm status/history, pods, events, pod describe and logs,
PVCs, the cluster's existing StorageClasses and nodes, and the values.yaml used):
-----
${diagnostics}
-----

Respond ONLY with a JSON object (no markdown fences, no text around it) of this exact shape:
{
  "root_cause": "one sentence",
  "explanation": "short explanation that cites the evidence above",
  "fix_commands": ["kubectl ..."],
  "values_changes": "changes needed in values.yaml or the chart, or empty string",
  "retry_recommended": true,
  "confidence": "low | medium | high"
}
Rules for fix_commands:
- Only kubectl or helm commands, one per item, non-interactive, always with -n ${ns}.
- No shell operators (; && || | > < backticks \$()).
- Never delete namespaces, PVs, PVCs or CRDs.
- If the real fix is a values.yaml or code change, leave fix_commands empty and describe it in values_changes.
- Never use placeholders such as your-provisioner, <name>, example or REPLACE_ME. Use only names that
  appear in the diagnostics. If you would need a value you cannot see, leave fix_commands empty and say
  what is missing in the explanation.

How to choose a fix:
- Prefer pointing the release at resources that ALREADY EXIST in the cluster over creating new ones.
  Example: if a PVC references a StorageClass that is missing, check the "storage classes" section and
  tell the user to set the chart's storageClass value (use the exact key path from the values.yaml
  section) to an existing class, preferring the one marked (default). Do not create a StorageClass.
- Do not put helm upgrade/install in fix_commands: the pipeline re-runs the deploy with values.yaml
  after the fix, so --set overrides would be lost. Put value changes in values_changes.
- Do not create or modify cluster-scoped resources (StorageClass, PersistentVolume, Namespace,
  ClusterRole, ClusterRoleBinding, CRD, Node).
- A wrong value in values.yaml is fixed in values_changes as the exact YAML to change, e.g.
  "primary.persistence.storageClass: rook-ceph-block".
"""
}

// ---------------------------------------------------------------- diagnostics

/**
 * Gather context from the cluster. Every command is allowed to fail.
 * cfg: namespace, release, logFile (helm output file), valuesFile (default values.yaml),
 *      maxChars (default 16000)
 */
def collectDiagnostics(Map cfg) {
    int maxChars = (cfg.maxChars ?: 16000) as int
    String out
    withEnv(["DIAG_NS=${cfg.namespace}", "DIAG_RELEASE=${cfg.release}",
             "DIAG_LOG=${cfg.logFile ?: 'helm-deploy.log'}", "DIAG_VALUES=${cfg.valuesFile ?: 'values.yaml'}"]) {
        out = sh(returnStdout: true, script: '''
            set +e +x
            mkdir -p .llm
            {
            echo "=== helm output (last 80 lines) ==="
            tail -n 80 "$DIAG_LOG" 2>/dev/null || echo "(no helm log file)"
            echo; echo "=== helm status ==="
            helm status "$DIAG_RELEASE" -n "$DIAG_NS" 2>&1 | head -n 40
            echo; echo "=== helm history ==="
            helm history "$DIAG_RELEASE" -n "$DIAG_NS" --max 5 2>&1
            echo; echo "=== pods ==="
            kubectl get pods -n "$DIAG_NS" -o wide 2>&1
            echo; echo "=== recent events ==="
            kubectl get events -n "$DIAG_NS" --sort-by=.lastTimestamp 2>&1 | tail -n 40
            # Pods that are not Running/Completed, or not fully ready (max 3)
            for p in $(kubectl get pods -n "$DIAG_NS" --no-headers 2>/dev/null \
                        | awk '{split($2,a,"/"); if (($3!="Running" && $3!="Completed") || ($3=="Running" && a[1]!=a[2])) print $1}' \
                        | head -n 3); do
              echo; echo "=== describe pod $p (tail) ==="
              kubectl describe pod "$p" -n "$DIAG_NS" 2>&1 | tail -n 40
              echo; echo "=== logs $p ==="
              kubectl logs "$p" -n "$DIAG_NS" --all-containers --tail=50 2>&1
              echo; echo "=== previous logs $p ==="
              kubectl logs "$p" -n "$DIAG_NS" --all-containers --previous --tail=30 2>&1
            done
            # Kept near the end: if the text is truncated, the start is cut, not this.
            echo; echo "=== PVCs in namespace ==="
            kubectl get pvc -n "$DIAG_NS" 2>&1
            for c in $(kubectl get pvc -n "$DIAG_NS" --no-headers 2>/dev/null | awk '$2!="Bound" {print $1}' | head -n 3); do
              echo; echo "=== describe pvc $c (tail) ==="
              kubectl describe pvc "$c" -n "$DIAG_NS" 2>&1 | tail -n 20
            done
            echo; echo "=== storage classes that exist in the cluster ==="
            kubectl get storageclass 2>&1
            echo; echo "=== nodes ==="
            kubectl get nodes -o wide 2>&1
            echo; echo "=== $DIAG_VALUES used for this deploy (secrets redacted, first 150 lines) ==="
            sed -E 's/^([[:space:]]*[A-Za-z0-9_-]*([Pp]assword|[Ss]ecret|[Tt]oken|[Aa]pi[Kk]ey)[A-Za-z0-9_-]*:[[:space:]]*).+$/\\1<redacted>/' \
                "$DIAG_VALUES" 2>/dev/null | head -n 150 || echo "(no values file)"
            } 2>&1
            true
        ''')
    }
    out = redact(out)
    if (out.length() > maxChars) {
        out = '...(truncated)...\n' + out.substring(out.length() - maxChars)
    }
    withEnv(["LLM_DIAG=${out}"]) {
        sh(script: '''set +x; printf '%s' "$LLM_DIAG" > .llm/diagnostics.txt''')
    }
    return out
}

// ---------------------------------------------------------------- display

/** Print both suggestions, then a short side-by-side comparison. */
def printComparison(Map results) {
    printSuggestion(results.ollama)
    printSuggestion(results.gemini)
    Map o = results.ollama
    Map g = results.gemini
    echo """
======================= OLLAMA vs GEMINI =======================
                 | Ollama                         | Gemini
Model            | ${pad(o.model, 30)} | ${g.model}
Answered         | ${pad(o.ok ? 'yes' : 'no', 30)} | ${g.ok ? 'yes' : 'no'}
Time (s)         | ${pad(o.elapsedSec, 30)} | ${g.elapsedSec}
Confidence       | ${pad(o.confidence, 30)} | ${g.confidence}
Fix commands     | ${pad(o.fix_commands.size(), 30)} | ${g.fix_commands.size()}
values.yaml fix  | ${pad(o.values_changes ? 'yes' : 'no', 30)} | ${g.values_changes ? 'yes' : 'no'}
Retry            | ${pad(o.retry_recommended ? 'recommended' : 'no', 30)} | ${g.retry_recommended ? 'recommended' : 'no'}
================================================================
"""
}

def printSuggestion(Map s) {
    String cmds = '    (none)'
    if (s.fix_commands) {
        List lines = []
        for (int i = 0; i < s.fix_commands.size(); i++) { lines << "    \$ ${s.fix_commands[i]}" }
        cmds = lines.join('\n')
    }
    echo """
================= AI SUGGESTION: ${s.provider} (${s.model}, ${s.elapsedSec}s) =================
Root cause : ${s.root_cause}
Confidence : ${s.confidence}
Retry      : ${s.retry_recommended ? 'recommended' : 'not recommended'}

Explanation:
${s.explanation}

Suggested commands (NOT run until you accept):
${cmds}

values.yaml / chart changes:
${s.values_changes ?: '(none)'}
"""
}

// ---------------------------------------------------------------- helpers

Map timed(String provider, String model, Closure body) {
    long t0 = System.currentTimeMillis()
    Map s
    try {
        s = body()
    } catch (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException e) {
        throw e
    } catch (e) {
        s = fallback("${provider} failed: ${e}")
    }
    s.provider = provider
    s.model = model ?: '(skipped)'
    s.elapsedSec = String.format('%.1f', (System.currentTimeMillis() - t0) / 1000.0d)
    return s
}

/** Turn a model's text reply into a suggestion Map (tolerates ```json fences). */
Map toSuggestion(String text) {
    Map s = parseJson(extractJsonObject(text))
    if (s == null) {
        Map f = fallback('Reply was not valid JSON, showing it as-is.')
        f.explanation = text
        f.raw = text
        return f
    }
    List cmds = []
    if (s.fix_commands instanceof List) {
        for (int i = 0; i < s.fix_commands.size(); i++) {
            String c = s.fix_commands[i]?.toString()?.trim()
            if (c) { cmds << c }
        }
    }
    return [
        ok               : true,
        root_cause       : (s.root_cause ?: 'n/a').toString(),
        explanation      : (s.explanation ?: '').toString(),
        fix_commands     : cmds,
        values_changes   : (s.values_changes ?: '').toString(),
        retry_recommended: s.retry_recommended == true,
        confidence       : (s.confidence ?: 'unknown').toString(),
        raw              : text
    ]
}

@NonCPS
String extractJsonObject(String text) {
    if (!text) { return '' }
    int a = text.indexOf('{'), b = text.lastIndexOf('}')
    return (a >= 0 && b > a) ? text.substring(a, b + 1) : text
}

/** Concatenate the text parts of candidates[0], skipping "thought" parts. */
@NonCPS
String geminiText(Map resp) {
    def c = resp.candidates
    if (!(c instanceof List) || c.isEmpty()) { return '' }
    def parts = c[0]?.content?.parts
    if (!(parts instanceof List)) { return '' }
    StringBuilder sb = new StringBuilder()
    for (p in parts) {
        if (p instanceof Map && p.text && p.thought != true) { sb.append(p.text) }
    }
    return sb.toString()
}

@NonCPS
String geminiReason(Map resp) {
    def c = resp.candidates
    String finish = (c instanceof List && !c.isEmpty()) ? "${c[0]?.finishReason}" : 'none'
    return "${finish}/${resp.promptFeedback?.blockReason}"
}

/**
 * Best-effort masking of secrets before anything leaves the cluster (Gemini is
 * an external service). Not a guarantee: keep real secrets out of values.yaml.
 */
@NonCPS
String redact(String text) {
    if (!text) { return '' }
    return text
        .replaceAll(/(?i)((?:password|passwd|secret|token|api[_-]?key|access[_-]?key)[A-Za-z0-9_.-]*"?\s*[:=]\s*"?)[^\s"',}]+/, '$1<redacted>')
        .replaceAll(/(?i)(bearer\s+)[A-Za-z0-9._~+\/=-]+/, '$1<redacted>')
        .replaceAll(/AIza[0-9A-Za-z_-]{30,}/, '<redacted-google-key>')
}

/**
 * Parse JSON into plain (serializable) HashMap/ArrayList. Returns null if the text
 * is not a JSON object. @NonCPS because the slurper is not CPS-serializable.
 */
@NonCPS
Map parseJson(String text) {
    try {
        def o = new groovy.json.JsonSlurperClassic().parseText(text ?: '')
        return (o instanceof Map) ? (Map) o : null
    } catch (Exception e) {
        return null
    }
}

@NonCPS
String pad(def v, int n) {
    String s = "${v}"
    return s.length() >= n ? s.substring(0, n) : s.padRight(n)
}

Map fallback(String msg) {
    return [ok: false, root_cause: msg, explanation: '', fix_commands: [], values_changes: '',
            retry_recommended: false, confidence: 'none', raw: '']
}
