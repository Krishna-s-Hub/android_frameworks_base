/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.server.vibrator;

import android.annotation.NonNull;
import android.os.Trace;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.vibrator.StepSegment;
import android.os.vibrator.VibrationEffectSegment;
import android.util.Slog;

import java.util.List;

/**
 * Represents the first step of a waveform sequence.
 *
 * <p>This step is responsible for the initial activation of the vibrator hardware for a sequence
 * of {@link StepSegment}s. Subsequent segments in the same waveform are handled by
 * {@link SetAmplitudeVibratorStep}, which also manages re-activating the vibrator after any
 * silent gaps.
 */
final class TurnOnWaveformVibratorStep extends AbstractComposedVibratorStep {

    TurnOnWaveformVibratorStep(VibrationStepConductor conductor, long scheduledStartTime,
            long intendedStartTime, HalVibrator vibrator, VibrationEffect.Composed effect,
            int index, int repeatIteration, long pendingVibratorOffDeadline) {
        super(conductor, Math.max(scheduledStartTime, pendingVibratorOffDeadline),
                intendedStartTime, vibrator, effect, index, repeatIteration,
                pendingVibratorOffDeadline);
    }

    @NonNull
    @Override
    public List<Step> play() {
        Trace.traceBegin(Trace.TRACE_TAG_VIBRATOR, "TurnOnWaveformVibratorStep");
        try {
            VibrationEffectSegment segment = effect.getSegments().get(segmentIndex);
            if (!(segment instanceof StepSegment stepSegment)) {
                Slog.w(VibrationThread.TAG,
                        "Ignoring wrong segment for a TurnOnWaveformVibratorStep: " + segment);
                return skipStep(getStartTime());
            }

            float amplitude = stepSegment.getAmplitude();
            // Replacing individual steps with fixed-duration pulses would distort amplitude
            // envelopes, gaps and repeat intervals. Leave those on the normal waveform path.
            long now = conductor.clock.uptimeMillis();
            if (!conductor.isInSession && mPendingVibratorOffDeadline <= now
                    && LiveTapWaveforms.getInstance() != null
                    && LiveTapWaveforms.isShortPulse(effect)) {
                VibrationAttributes attrs = getVibration().callerInfo.attrs;
                int usage = attrs.getUsage();
                float pulseAmplitude = amplitude;
                if (attrs.getUsageClass() == VibrationAttributes.USAGE_CLASS_FEEDBACK) {
                    int intensity = conductor.vibrationSettings.getCurrentIntensity(usage);
                    if (intensity == Vibrator.VIBRATION_INTENSITY_OFF) {
                        intensity = conductor.vibrationSettings.getDefaultIntensity(usage);
                    }
                    pulseAmplitude = LiveTapWaveforms.limitFeedbackAmplitude(amplitude, intensity);
                }
                conductor.nextVibratorCallbackStepId(getVibratorId());
                long duration = vibrator.onShortHaptic(
                        stepSegment.getDuration(), pulseAmplitude, usage);
                if (duration > 0) {
                    getVibration().stats.reportVibratorOn(duration);
                    long endTime = vibrator.getShortHapticEndTime();
                    if (endTime > 0) {
                        // Keep the motor pending until completion, even if cancellation arrives
                        // just after the scheduled end time.
                        handleVibratorOnResult(duration);
                        return nextSteps(endTime, /* segmentsPlayed= */ 1);
                    }
                    mVibratorOnResult = duration;
                    mPendingVibratorOffDeadline = conductor.clock.uptimeMillis() + duration;
                    return nextSteps(mPendingVibratorOffDeadline, /* segmentsPlayed= */ 1);
                }
            }

            long onDuration = getVibratorOnDurationForWaveform(effect, segmentIndex);
            if (VibrationThread.DEBUG) {
                Slog.d(VibrationThread.TAG, "Turning on vibrator " + getVibratorId() + " for "
                        + onDuration + "ms");
            }
            long vibratorOnResult = turnVibratorOn(onDuration);
            if (vibratorOnResult <= 0) {
                // Error turning vibrator ON, cancel the waveform playback.
                return cancelStep();
            }

            changeAmplitude(amplitude);

            return nextSteps(getStartTime() + stepSegment.getDuration(), 1,
                    /* isWaveformAlreadyOn= */ true);
        } finally {
            Trace.traceEnd(Trace.TRACE_TAG_VIBRATOR);
        }
    }
}
