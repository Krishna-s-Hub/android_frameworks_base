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

import android.annotation.Nullable;
import android.hardware.vibrator.IVibrator;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.util.Slog;

/**
 * Manages the Binder extension connection to the OPlus LiveTap vibrator HAL
 * ({@code IOplusVibrator} attached to {@code IVibrator/default}).
 *
 * Uses raw {@link IBinder} transactions rather than linking generated AIDL stubs so devices
 * that do not sync {@code hardware/oplus} still compile cleanly without a Soong dependency.
 */
final class LiveTapVibratorService {
    private static final String TAG = "LiveTapVibratorService";
    private static final String VIBRATOR_DESCRIPTOR = IVibrator.DESCRIPTOR + "/default";
    private static final String OPLUS_VIBRATOR_DESCRIPTOR =
            "vendor.oplus.hardware.oplusvibrator.IOplusVibrator";

    // AIDL transaction codes matching vendor.oplus.hardware.oplusvibrator.IOplusVibrator.
    private static final int TRANSACTION_LINEAR_MOTOR_VIBRATOR_OFF =
            IBinder.FIRST_CALL_TRANSACTION + 13;
    private static final int TRANSACTION_LINEAR_MOTOR_VIBRATOR_ON =
            IBinder.FIRST_CALL_TRANSACTION + 14;
    private static final int TRANSACTION_SET_VMAX = IBinder.FIRST_CALL_TRANSACTION + 18;

    private volatile IBinder mOplusVibratorBinder;

    @FunctionalInterface
    private interface ParcelWriter {
        void write(Parcel data);
    }

    private synchronized IBinder getService() {
        if (mOplusVibratorBinder != null) {
            return mOplusVibratorBinder;
        }

        IVibrator vibratorHal = IVibrator.Stub.asInterface(
                ServiceManager.getService(VIBRATOR_DESCRIPTOR));
        if (vibratorHal == null) {
            Slog.w(TAG, "Failed to get vibrator HAL service");
            return null;
        }

        try {
            IBinder binder = vibratorHal.asBinder().getExtension();
            if (binder == null) {
                Slog.e(TAG, "Extension binder is null; LiveTap HAL may not be running");
                return null;
            }
            binder = Binder.allowBlocking(binder);
            String descriptor = binder.getInterfaceDescriptor();
            if (!OPLUS_VIBRATOR_DESCRIPTOR.equals(descriptor)) {
                Slog.w(TAG, "Unexpected vibrator extension descriptor: " + descriptor);
                return null;
            }
            binder.linkToDeath(this::resetServiceProxy, 0);
            mOplusVibratorBinder = binder;
            Slog.i(TAG, "LiveTap vibrator service connected");
            return binder;
        } catch (Exception e) {
            Slog.e(TAG, "Failed to connect to LiveTap extension", e);
            return null;
        }
    }

    private boolean transact(String errorMessage, int code, ParcelWriter writer) {
        IBinder binder = getService();
        if (binder == null) {
            return false;
        }
        Parcel data = Parcel.obtain(binder);
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(OPLUS_VIBRATOR_DESCRIPTOR);
            if (writer != null) {
                writer.write(data);
            }
            if (!binder.transact(code, data, reply, 0)) {
                throw new RemoteException("OPlus vibrator transaction " + code + " unimplemented");
            }
            reply.readException();
            return true;
        } catch (RemoteException e) {
            Slog.e(TAG, errorMessage, e);
            resetServiceProxy();
        } catch (Exception e) {
            Slog.e(TAG, errorMessage, e);
        } finally {
            reply.recycle();
            data.recycle();
        }
        return false;
    }

    boolean hasMotorControl() {
        return getService() != null;
    }

    boolean playWaveform(@Nullable LiveTapWaveforms.Waveform waveform, int intensity) {
        if (waveform == null) {
            return false;
        }
        return transact("Failed to play LiveTap waveform", TRANSACTION_LINEAR_MOTOR_VIBRATOR_ON,
                data -> {
                    data.writeInt(waveform.id());
                    data.writeInt(intensity);
                    data.writeBoolean(waveform.rtp());
                });
    }

    boolean setMotorLevel(int level) {
        return transact("Failed to set LiveTap motor level", TRANSACTION_SET_VMAX,
                data -> data.writeInt(level));
    }

    boolean stopWaveform() {
        return transact("Failed to stop LiveTap waveform", TRANSACTION_LINEAR_MOTOR_VIBRATOR_OFF,
                null);
    }

    private synchronized void resetServiceProxy() {
        mOplusVibratorBinder = null;
    }
}
