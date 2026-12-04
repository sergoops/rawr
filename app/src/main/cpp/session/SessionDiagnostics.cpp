// Diagnostics surface, audit sinks.
#include "session/SessionEngine.h"

#include <string_view>

#include "diagnostics/logging/NativeLog.h"

namespace rawrcam::session {

namespace {
// Still-capture stage lines worth having in logcat on every build: they carry
// the capture latency split (queue wait, demosaic, render, GPU passes).
bool isCaptureStageLine(std::string_view line) {
    static constexpr std::string_view kPrefixes[] = {
        "STILL_QUEUE_JOB_STARTED", "STILL_QUEUE_JOB_FINISHED", "AMAZE_STILL_PROCESS_",
        "RCD_STILL_PROCESS_",      "RCDVNG_STILL_PROCESS_",    "RENDERED_STILL_MEMORY_",
        "STILL_GPU_TIMING",        "STILL_RENDER_STAGE",
    };
    for (const auto prefix : kPrefixes)
        if (line.substr(0, prefix.size()) == prefix) return true;
    return false;
}
}  // namespace

void SessionEngine::recordCaptureDiagnostic(const std::string& line) {
    if (isCaptureStageLine(line)) LOGI("STILL_STAGE %s", line.c_str());
    appendDiagnostic(line);
}

void SessionEngine::recordPipelineAuditLine(const std::string& line) {
    if (diagnosticSink_) diagnosticSink_->appendPipelineAudit(line);
}

void SessionEngine::recordDiagnosticLine(const std::string& line) {
    if (diagnosticSink_) {
        diagnosticSink_->appendValidation(line);
        diagnosticSink_->appendDcgSession(line);
    }
}

void SessionEngine::appendDiagnostic(const std::string& line) {
    if (diagnosticSink_) diagnosticSink_->appendValidation(line);
}

void SessionEngine::flushDiagnostics() {
    if (diagnosticSink_) diagnosticSink_->flush();
    if (frameAuditWriter_) frameAuditWriter_->flush();
}

}  // namespace rawrcam::session
