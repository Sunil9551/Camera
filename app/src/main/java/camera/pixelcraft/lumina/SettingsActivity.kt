/*
 * Copyright 2026 Sunil Kumar
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://apache.org
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package camera.pixelcraft.lumina

import android.content.Context
import android.graphics.Color
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.util.Size
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.util.ArrayList
import java.util.Collections
import java.util.Locale

class SettingsActivity : AppCompatActivity() {
    private lateinit var spinnerResolution: Spinner
    private lateinit var settingsManager: SettingsManager
    private lateinit var supportedSizes: List<Size>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        settingsManager = SettingsManager(this)
        spinnerResolution = findViewById(R.id.spinnerResolution)
        val btnSave: Button = findViewById(R.id.btnSaveSettings)

        supportedSizes = loadSupportedSizes()
        setupSpinner()
        loadCurrentSettings()

        btnSave.setOnClickListener {
            saveSettings()
            finish()
        }
    }

    private fun loadSupportedSizes(): List<Size> {
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        try {
            val cameraId = CameraCapabilities.findDefaultCameraId(manager)
            if (cameraId != null) {
                return CameraCapabilities.getSupportedVideoSizes(
                    manager.getCameraCharacteristics(cameraId)
                )
            }
        } catch (e: CameraAccessException) {
            e.printStackTrace()
        } catch (e: RuntimeException) {
            e.printStackTrace()
        }
        return ArrayList(Collections.singletonList(Size(640, 480)))
    }

    private fun setupSpinner() {
        val labels = ArrayList<String>()
        for (size in supportedSizes) {
            labels.add(String.format(Locale.US, "%d×%d", size.width, size.height))
        }

        val adapter = object : ArrayAdapter<String>(
            this,
            android.R.layout.simple_spinner_item,
            labels
        ) {
            override fun getDropDownView(
                position: Int,
                convertView: View?,
                parent: ViewGroup
            ): View {
                val view = super.getDropDownView(position, convertView, parent)
                (view as TextView).setTextColor(Color.WHITE)
                return view
            }
        }
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinnerResolution.adapter = adapter
    }

    private fun loadCurrentSettings() {
        val current = CameraCapabilities.chooseVideoSize(
            supportedSizes,
            settingsManager.getResolutionWidth(),
            Int.MAX_VALUE
        )
        val position = if (current != null) supportedSizes.indexOf(current) else 0
        spinnerResolution.setSelection(position.coerceAtLeast(0))
    }

    private fun saveSettings() {
        val position = spinnerResolution.selectedItemPosition
        if (position >= 0 && position < supportedSizes.size) {
            settingsManager.setResolutionWidth(supportedSizes[position].width)
        }
    }
}
