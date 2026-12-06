// vars/llmSuggest.groovy  (put this in the jenkins-lib shared library)
//
// Collects failure context from the cluster, sends the SAME prompt to two models
// through the cluster's LLM gateway (LiteLLM, OpenAI-compatible API) in parallel,
// and returns both structured suggestions so they can be compared. It never runs
// anything a model says: that is left to aiDeployer, after a human accepts.
//
// The pipeline only knows the gateway URL, one gateway key and two model aliases
// (default ollama-qwen and gemini-flash). Which real model each alias means, the
// Gemini API key, retries and timeouts all live in the gateway's config.
//
// Requires: curl, kubectl and helm in the build container; the Credentials
// Binding plugin (withCredentials) and a Secret text credential `llm_gateway_key`.
// No other plugins: JSON is parsed with JsonSlurperClassic.
//
// All files under .llm/ are written by `sh` (inside the build container), never
// by writeFile/writeJSON: on Kubernetes pod agents those run as the jnlp user,
// which cannot write into a directory `sh` created as root.

/**
 * cfg keys:
 *   namespace, release
 *   diagnostics      (String, from collectDiagnostics)
 *   error            (String, the Jenkins error message)
 *   gatewayUrl       (default http://litellm-litellm-gateway.litellm.svc.cluster.local:4000)
 *   gatewayCredentialsId (default llm_gateway_key)
 *   ollamaAlias      (default ollama-qwen; empty string skips it)
 *   geminiAlias      (default gemini-flash; empty string skips it)
 *   responseFormat   (json_schema | json_object | none, default json_schema)
 *   timeoutSec       (default 200, a bit above the gateway's own request_timeout)
 *
 * Returns [ollama: Map, gemini: Map]. Each Map has: provider, model, servedBy, ok,
 * elapsedSec, promptTokens, completionTokens, root_cause, explanation,
 * fix_commands (List<String>), values_changes, retry_recommended, confidence, raw.
 */
def call(Map cfg) {
    String prompt = buildPrompt(cfg.namespace, cfg.release, cfg.error, redact(cfg.diagnostics ?: ''))
    sh 'set +x; mkdir -p .llm'

    String ollamaAlias = cfg.containsKey('ollamaAlias') ? (cfg.ollamaAlias ?: '') : 'ollama-qwen'
    String geminiAlias = cfg.containsKey('geminiAlias') ? (cfg.geminiAlias ?: '') : 'gemini-flash'

    Map results = [:]
    // One failing model never breaks the other: each branch catches everything.
    parallel(
        ollama: {
            results.ollama = timed('Ollama', ollamaAlias) {
                ollamaAlias ? askGateway(cfg, 'ollama', ollamaAlias, prompt) : fallback('Ollama skipped (no model alias set).')
            }
        },
        gemini: {
            results.gemini = timed('Gemini', geminiAlias) {
                geminiAlias ? askGateway(cfg, 'gemini', geminiAlias, prompt) : fallback('Gemini skipped (no model alias set).')
            }
        }
    )
    return results
}

// ---------------------------------------------------------------- gateway

/** One OpenAI-style chat completion through the gateway. tag names the files in .llm/. */
Map askGateway(Map cfg, String tag, String alias, String prompt) {
    String url = (cfg.gatewayUrl ?: 'http://litellm-litellm-gateway.litellm.svc.cluster.local:4000').replaceAll('/+$', '')
    String credId = cfg.gatewayCredentialsId ?: 'llm_gateway_key'
    Map body = [model: alias, messages: [[role: 'user', content: prompt]]]
    String fmt = cfg.responseFormat ?: 'json_schema'
    if (fmt == 'json_schema') {
        body.response_format = [type: 'json_schema', json_schema: [name: 'deploy_fix', strict: true, schema: suggestionSchema()]]
    } else if (fmt == 'json_object') {
        body.response_format = [type: 'json_object']
    }

    String respText
    try {
        withCredentials([string(credentialsId: credId, variable: 'LLM_GW_KEY')]) {
            withEnv(["LLM_URL=${url}/v1/chat/completions", "LLM_TAG=${tag}",
                     "LLM_TIMEOUT=${cfg.timeoutSec ?: 200}",
                     "LLM_REQ=${groovy.json.JsonOutput.toJson(body)}"]) {
                // Single-quoted script: the key is expanded by the shell, never by
                // Groovy, and goes in a header file (printf is a builtin, so it never
                // shows up in `ps`) that is deleted on exit.
                respText = sh(returnStdout: true, script: '''
                    set +x +e
                    hdr=".llm/.$LLM_TAG-header"
                    trap 'rm -f "$hdr"' EXIT
                    umask 077
                    printf 'Authorization: Bearer %s\\n' "$LLM_GW_KEY" > "$hdr"
                    printf '%s' "$LLM_REQ" > ".llm/$LLM_TAG-request.json"
                    code=$(curl -sS --max-time "$LLM_TIMEOUT" -o ".llm/$LLM_TAG-response.json" -w '%{http_code}' \
                         -H 'Content-Type: application/json' -H @"$hdr" \
                         --data @".llm/$LLM_TAG-request.json" "$LLM_URL" 2>".llm/$LLM_TAG-curl.err")
                    if [ "$code" = "200" ]; then cat ".llm/$LLM_TAG-response.json"
                    else echo "__LLM_FAILED__ http=$code $(head -c 400 ".llm/$LLM_TAG-response.json" ".llm/$LLM_TAG-curl.err" 2>/dev/null)"; fi
                ''').trim()
            }
        }
    } catch (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException e) {
        throw e
    } catch (e) {
        return fallback("Gateway call not sent (is '${credId}' a Secret text credential?): ${e.message}")
    }
    if (!respText || respText.startsWith('__LLM_FAILED__')) {
        return fallback("Gateway call for '${alias}' failed (${respText ?: 'empty response'}). See the guide's verify table.")
    }
    Map resp = parseJson(respText)
    if (resp == null) { return fallback("Gateway returned non-JSON: ${respText.take(300)}") }

    String text = chatText(resp)
    if (!text) { return fallback("Model '${alias}' returned no text (finish_reason: ${finishReason(resp)}).") }
    Map s = toSuggestion(text)
    s.servedBy = (resp.model ?: alias).toString()
    s.promptTokens = resp.usage?.prompt_tokens ?: '?'
    s.completionTokens = resp.usage?.completion_tokens ?: '?'
    return s
}

/** JSON schema for response_format, so both models return the same shape. */
Map suggestionSchema() {
    return [
        type: 'object',
        additionalProperties: false,
        required: ['root_cause', 'explanation', 'fix_commands', 'values_changes', 'retry_recommended', 'confidence'],
        properties: [
            root_cause       : [type: 'string'],
            explanation      : [type: 'string'],
            fix_commands     : [type: 'array', items: [type: 'string']],
            values_changes   : [type: 'string'],
            retry_recommended: [type: 'boolean'],
            confidence       : [type: 'string', enum: ['low', 'medium', 'high']]
        ]
    ]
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

How to read the diagnostics:
- The FAILURE STAGE line and the helm output are the PRIMARY EVIDENCE. Base root_cause on them.
  Everything after them is supporting context only.
- If the stage is PRE-DEPLOY (chart/repository fetch or rendering), nothing was installed: do not
  blame pods, storage, RBAC or nodes. For a repository/network failure, fix_commands must be empty;
  explain the likely cause (network egress, DNS, proxy, repo URL or the repo being slow/down) and
  suggest pipeline or values changes (for example retrying, or installing the chart from its OCI
  registry instead of the HTTP repo) in values_changes.
- Lines saying "not readable by the Jenkins service account" are the pipeline's own limited read
  permissions. They are NEVER the root cause and must never lead to RBAC fix commands.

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
  ClusterRole, ClusterRoleBinding, CRD, Node), and never change RBAC (Roles, RoleBindings,
  ServiceAccounts): a human must do that outside the pipeline.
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
            # Run kubectl/helm; if the agent's service account may not read it, say so
            # plainly instead of passing "Forbidden" noise that the LLM mistakes for the cause.
            k() {
              o=$("$@" 2>&1)
              if printf '%s' "$o" | grep -qiE 'forbidden|cannot (list|get) resource'; then
                echo "(not readable by the Jenkins service account; this is a pipeline read permission, NOT the cause of the failure)"
              else
                printf '%s\\n' "$o"
              fi
            }

            # Classify where the deploy failed, from the helm output.
            stage="deploy (chart installed, resources did not become ready)"
            if grep -qiE "failed to update the following repositories|unable to get an update from|looks like .* is not a valid chart repository|failed to fetch|failed to download|no such host|connection refused|i/o timeout|tls handshake timeout" "$DIAG_LOG" 2>/dev/null \
               && ! grep -qiE "^(Release|STATUS:|REVISION:)" "$DIAG_LOG" 2>/dev/null; then
              stage="PRE-DEPLOY: fetching the chart/repository failed (network, DNS, proxy or repo URL). Nothing was installed, so cluster state is irrelevant."
            elif grep -qiE "parse error|yaml:|values don.t meet the specifications|template:|execution error" "$DIAG_LOG" 2>/dev/null; then
              stage="PRE-DEPLOY: chart rendering/validation failed (values.yaml or template error). Nothing was installed."
            elif grep -qiE "is forbidden|unauthorized|cannot (create|patch|get) resource" "$DIAG_LOG" 2>/dev/null; then
              stage="DEPLOY: helm was refused by the API server (RBAC of the Jenkins service account)."
            fi
            echo "=== FAILURE STAGE ==="
            echo "$stage"
            echo; echo "=== helm output (PRIMARY EVIDENCE, last 80 lines) ==="
            tail -n 80 "$DIAG_LOG" 2>/dev/null || echo "(no helm log file)"

            case "$stage" in
              PRE-DEPLOY*)
                echo; echo "=== cluster state not collected: the failure happened before anything was deployed ==="
                echo; echo "=== $DIAG_VALUES (secrets redacted, first 150 lines) ==="
                sed -E 's/^([[:space:]]*[A-Za-z0-9_-]*([Pp]assword|[Ss]ecret|[Tt]oken|[Aa]pi[Kk]ey)[A-Za-z0-9_-]*:[[:space:]]*).+$/\\1<redacted>/' \
                    "$DIAG_VALUES" 2>/dev/null | head -n 150
                exit 0 ;;
            esac

            echo; echo "=== helm status ==="
            k helm status "$DIAG_RELEASE" -n "$DIAG_NS" | head -n 40
            echo; echo "=== helm history ==="
            k helm history "$DIAG_RELEASE" -n "$DIAG_NS" --max 5
            echo; echo "=== pods ==="
            k kubectl get pods -n "$DIAG_NS" -o wide
            echo; echo "=== recent events ==="
            k kubectl get events -n "$DIAG_NS" --sort-by=.lastTimestamp | tail -n 40
            # Pods that are not Running/Completed, or not fully ready (max 3)
            for p in $(kubectl get pods -n "$DIAG_NS" --no-headers 2>/dev/null \
                        | awk '{split($2,a,"/"); if (($3!="Running" && $3!="Completed") || ($3=="Running" && a[1]!=a[2])) print $1}' \
                        | head -n 3); do
              echo; echo "=== describe pod $p (tail) ==="
              k kubectl describe pod "$p" -n "$DIAG_NS" | tail -n 40
              echo; echo "=== logs $p ==="
              k kubectl logs "$p" -n "$DIAG_NS" --all-containers --tail=50
              echo; echo "=== previous logs $p ==="
              k kubectl logs "$p" -n "$DIAG_NS" --all-containers --previous --tail=30
            done
            echo; echo "=== PVCs in namespace ==="
            k kubectl get pvc -n "$DIAG_NS"
            for c in $(kubectl get pvc -n "$DIAG_NS" --no-headers 2>/dev/null | awk '$2!="Bound" {print $1}' | head -n 3); do
              echo; echo "=== describe pvc $c (tail) ==="
              k kubectl describe pvc "$c" -n "$DIAG_NS" | tail -n 20
            done
            echo; echo "=== storage classes that exist in the cluster ==="
            k kubectl get storageclass
            echo; echo "=== nodes ==="
            k kubectl get nodes -o wide
            echo; echo "=== $DIAG_VALUES used for this deploy (secrets redacted, first 150 lines) ==="
            sed -E 's/^([[:space:]]*[A-Za-z0-9_-]*([Pp]assword|[Ss]ecret|[Tt]oken|[Aa]pi[Kk]ey)[A-Za-z0-9_-]*:[[:space:]]*).+$/\\1<redacted>/' \
                "$DIAG_VALUES" 2>/dev/null | head -n 150 || echo "(no values file)"
            true
        ''')
    }
    out = redact(out)
    if (out.length() > maxChars) {
        // Keep the start (failure stage + helm output, the primary evidence) and the end.
        int head = Math.min(5000, (int) (maxChars / 3))
        out = out.substring(0, head) + '\n...(truncated)...\n' + out.substring(out.length() - (maxChars - head))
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
=============== OLLAMA vs GEMINI (via LLM gateway) ===============
                 | Ollama                         | Gemini
Gateway alias    | ${pad(o.model, 30)} | ${g.model}
Served by        | ${pad(o.servedBy ?: '-', 30)} | ${g.servedBy ?: '-'}
Tokens in/out    | ${pad("${o.promptTokens ?: '-'}/${o.completionTokens ?: '-'}", 30)} | ${g.promptTokens ?: '-'}/${g.completionTokens ?: '-'}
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

/** Text of choices[0].message.content (a string, or a list of {type:text} parts). */
@NonCPS
String chatText(Map resp) {
    def c = resp.choices
    if (!(c instanceof List) || c.isEmpty()) { return '' }
    def content = c[0]?.message?.content
    if (content instanceof String) { return content }
    if (content instanceof List) {
        StringBuilder sb = new StringBuilder()
        for (p in content) { if (p instanceof Map && p.text) { sb.append(p.text) } }
        return sb.toString()
    }
    return ''
}

@NonCPS
String finishReason(Map resp) {
    def c = resp.choices
    return (c instanceof List && !c.isEmpty()) ? "${c[0]?.finish_reason}" : 'none'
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
