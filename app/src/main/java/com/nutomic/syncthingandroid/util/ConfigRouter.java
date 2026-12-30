package com.nutomic.syncthingandroid.util;

import android.content.Context;
import android.util.Log;

import com.nutomic.syncthingandroid.model.Device;
import com.nutomic.syncthingandroid.model.Folder;
import com.nutomic.syncthingandroid.service.RestApi;

import java.util.ArrayList;
import java.util.List;

/**
 * Provides transparent access to the config if ...
 * a) Syncthing is running and REST API is available.
 * b) Syncthing is NOT running and config.xml is accessed.
 */
public class ConfigRouter {

    private static final String TAG = "ConfigRouter";
    private final Context mContext;

    private ConfigXml configXml;

    public ConfigRouter(Context context) {
        mContext = context;
        configXml = new ConfigXml(mContext);
    }

    public List<Folder> getFolders(RestApi restApi) {
        if (restApi == null || !restApi.isConfigLoaded()) {
            // Syncthing is not running or REST API is not (yet) available.
            configXml.loadConfig();
            return configXml.getFolders();
        }

        // Syncthing is running and REST API is available.
        return restApi.getFolders();
    }

    public List<Folder> getSharedFolders(String deviceID) {
        List<Folder> folders = getFolders(null);
        List<Folder> sharedFolders = new ArrayList<>();

        for (Folder folder : folders) {
            if (folder.getDevice(deviceID) != null) {
                // "device" is sharing "folder".
                sharedFolders.add(folder);
            }
        }

        return sharedFolders;
    }

    public void ignoreFolder(RestApi restApi,
                             final String deviceId,
                             final String folderId,
                             final String folderLabel) {
        if (restApi == null || !restApi.isConfigLoaded()) {
            Log.e(TAG,
                "ignoreFolder failed, Syncthing is not running or REST API is not (yet) available" +
                    ".");
            return;
        }

        // Syncthing is running and REST API is available.
        restApi.ignoreFolder(
            deviceId,
            folderId,
            folderLabel
        );       // This will send the config afterwards.
    }

    public List<Device> getDevices(RestApi restApi, Boolean includeLocal) {
        List<Device> devices;

        if (restApi == null || !restApi.isConfigLoaded()) {
            // Syncthing is not running or REST API is not (yet) available.
            configXml.loadConfig();
            devices = configXml.getDevices(includeLocal);
        } else {
            // Syncthing is running and REST API is available.
            devices = restApi.getDevices(includeLocal);
        }

        return devices;
    }

    public void ignoreDevice(RestApi restApi,
                             final String deviceID,
                             final String deviceName,
                             final String deviceAddress) {
        if (restApi == null || !restApi.isConfigLoaded()) {
            Log.e(TAG,
                "ignoreDevice failed, Syncthing is not running or REST API is not (yet) available" +
                    ".");
            return;
        }

        // Syncthing is running and REST API is available.
        restApi.ignoreDevice(
            deviceID,
            deviceName,
            deviceAddress
        );       // This will send the config afterwards.
    }

}
