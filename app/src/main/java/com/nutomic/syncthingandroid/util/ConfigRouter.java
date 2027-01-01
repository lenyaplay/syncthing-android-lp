package com.nutomic.syncthingandroid.util;

import android.content.Context;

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

}
