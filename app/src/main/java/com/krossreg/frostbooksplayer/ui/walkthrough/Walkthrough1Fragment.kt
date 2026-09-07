package com.krossreg.frostbooksplayer.ui.walkthrough

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.ui.walkthrough.WalkthroughActivity

class Walkthrough1Fragment : Fragment() {

    private lateinit var grantBtn: Button

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val notificationGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions[Manifest.permission.POST_NOTIFICATIONS] == true
        } else {
            true // Not required on older Android versions
        }

        if (notificationGranted) {
            updatePermissionStatus(true)
        } else {
            Toast.makeText(requireContext(), "Note: Notification permission was denied. You can enable it later in settings.", Toast.LENGTH_LONG).show()
            updatePermissionStatus(false)
        }
    }

    companion object {
        fun newInstance(): Walkthrough1Fragment {
            return Walkthrough1Fragment()
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        val view = inflater.inflate(R.layout.walkthrough_1, container, false)

        // Setup skip button
        val skipBtn = view.findViewById<TextView>(R.id.skip1)
        skipBtn?.setOnClickListener {
            (activity as? WalkthroughActivity)?.finishWalkthrough()
        }

        // Setup next button - no longer blocks on storage permissions since we use SAF
        val nextBtn = view.findViewById<TextView>(R.id.next1)
        nextBtn?.setOnClickListener {
            (activity as? WalkthroughActivity)?.navigateToNextStep()
        }

        grantBtn = view.findViewById(R.id.grant_permissions_btn)
        grantBtn.setOnClickListener {
            requestPermissions()
        }

        updatePermissionStatus(hasNotificationPermission())

        return view
    }

    private fun hasNotificationPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun requestPermissions() {
        val permissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        // If no permissions needed (pre-Android 13), mark as granted immediately
        if (permissions.isEmpty()) {
            updatePermissionStatus(true)
            return
        }

        try {
            requestPermissionLauncher.launch(permissions.toTypedArray())
        } catch (e: Exception) {
            Toast.makeText(requireContext(), "Error requesting permissions: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updatePermissionStatus(isGranted: Boolean) {
        if (isGranted) {
            // Once everything is granted the button becomes the way forward instead of
            // a dead "granted" label that strands the user on this page.
            grantBtn.text = getString(R.string.permissions_continue)
            grantBtn.isEnabled = true
            grantBtn.alpha = 1f
            grantBtn.setOnClickListener {
                (activity as? WalkthroughActivity)?.navigateToNextStep()
            }
        } else {
            grantBtn.text = getString(R.string.grant_permissions)
            grantBtn.isEnabled = true
            grantBtn.alpha = 1f
            grantBtn.setOnClickListener {
                requestPermissions()
            }
        }
    }
}
