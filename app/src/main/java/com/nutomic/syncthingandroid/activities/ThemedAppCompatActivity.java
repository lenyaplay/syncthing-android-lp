package com.nutomic.syncthingandroid.activities;

import android.content.SharedPreferences;
import android.os.Bundle;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.core.view.WindowCompat;
import androidx.preference.PreferenceManager;

import com.nutomic.syncthingandroid.service.Constants;

/**
 * Provides a themed instance of AppCompatActivity.
 */
public abstract class ThemedAppCompatActivity extends AppCompatActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // Opt-in to edge-to-edge
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);

        // Load theme (defensive against legacy backups that stored PREF_APP_THEME as Integer).
        SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(this);
        Object rawTheme = sharedPreferences.getAll().get(Constants.PREF_APP_THEME);
        int prefAppTheme = AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM;
        if (rawTheme != null) {
            try {
                prefAppTheme = Integer.parseInt(rawTheme.toString());
            } catch (NumberFormatException ignored) {
                prefAppTheme = AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM;
            }
        }
        AppCompatDelegate.setDefaultNightMode(prefAppTheme);
        super.onCreate(savedInstanceState);
    }
}
