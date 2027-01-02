package com.nutomic.syncthingandroid.util;

import android.content.Context;
import android.os.Build;
import android.os.Environment;
import android.text.TextUtils;
import android.util.Log;

import androidx.preference.PreferenceManager;

import com.nutomic.syncthingandroid.R;
import com.nutomic.syncthingandroid.device.DeviceValidator;
import com.nutomic.syncthingandroid.http.retrofit.data.dto.CreateFolderConfigDto;
import com.nutomic.syncthingandroid.http.retrofit.data.dto.CreateFolderConfigDtoKt;
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto;
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto;
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderDeviceDto;
import com.nutomic.syncthingandroid.http.retrofit.data.dto.GuiConfigDto;
import com.nutomic.syncthingandroid.http.retrofit.data.dto.IgnoredFolderDto;
import com.nutomic.syncthingandroid.http.retrofit.data.dto.MinDiskFreeDto;
import com.nutomic.syncthingandroid.http.retrofit.data.dto.OptionsConfigDto;
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchDeviceConfigDto;
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchGuiConfigDto;
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchOptionsConfigDto;
import com.nutomic.syncthingandroid.http.retrofit.data.dto.VersioningDto;
import com.nutomic.syncthingandroid.http.retrofit.data.dto.XattrFilterDto;
import com.nutomic.syncthingandroid.http.retrofit.data.dto.XattrFilterEntryDto;
import com.nutomic.syncthingandroid.service.AppPrefs;
import com.nutomic.syncthingandroid.service.Constants;
import com.nutomic.syncthingandroid.service.SyncthingRunnable;
import com.nutomic.syncthingandroid.util.FileUtils.ExternalStorageDirType;

import org.mindrot.jbcrypt.BCrypt;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerException;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;

/**
 * Provides direct access to the config.xml file in the file system.
 * This class should only be used if the syncthing API is not available (usually during startup).
 */
public class ConfigXml {

    private static final String TAG = "ConfigXml";

    private Boolean ENABLE_VERBOSE_LOG = false;

    public class OpenConfigException extends RuntimeException {
    }

    /**
     * Compares devices by name, uses the device ID as fallback if the name is empty
     */
    private final static Comparator<DeviceConfigDto> DEVICES_COMPARATOR = (lhs, rhs) -> {
        String lhsName = !lhs.getName().isEmpty() ? lhs.getName() : lhs.getDeviceID();
        String rhsName = !rhs.getName().isEmpty() ? rhs.getName() : rhs.getDeviceID();
        return lhsName.compareTo(rhsName);
    };

    /**
     * Compares folders by labels, uses the folder ID as fallback if the label is empty
     */
    private final static Comparator<FolderConfigDto> FOLDERS_COMPARATOR = (lhs, rhs) -> {
        String lhsLabel = !lhs.getLabel().isEmpty() ? lhs.getLabel() : lhs.getId();
        String rhsLabel = !rhs.getLabel().isEmpty() ? rhs.getLabel() : rhs.getId();
        return lhsLabel.compareTo(rhsLabel);
    };

    public static final Object FILE_LOCK = new Object();

    private final Context mContext;

    private final File mConfigFile;

    private Document mConfig;

    public ConfigXml(Context context) {
        mContext = context;
        ENABLE_VERBOSE_LOG = AppPrefs.getPrefVerboseLog(context);
        mConfigFile = Constants.getConfigFile(mContext);
    }

    public void loadConfig() throws OpenConfigException {
        synchronized (FILE_LOCK) {
            parseConfig();
            updateIfNeeded();
        }
    }

    /**
     * Parses `config.xml` without running migrations or rewriting the file.
     */
    public void loadConfigReadOnly() throws OpenConfigException {
        synchronized (FILE_LOCK) {
            parseConfig();
        }
    }

    /**
     * This should run within an AsyncTask as it can cause a full CPU load
     * for more than 30 seconds on older phone hardware.
     */
    public void generateConfig() throws OpenConfigException,
        SyncthingRunnable.ExecutableNotFoundException {
        // Create new secret keys and config.
        Log.i(TAG, "(Re)Generating keys and config.");
        new SyncthingRunnable(mContext, SyncthingRunnable.Command.generate).run(true);
        parseConfig();
        Boolean changed = false;

        // Set local device name.
        Log.i(TAG, "Starting syncthing to retrieve local device id.");
        String localDeviceID = getLocalDeviceIDandStoreToPref();
        if (!TextUtils.isEmpty(localDeviceID)) {
            changed = changeLocalDeviceName(localDeviceID) || changed;
        }

        // Change default folder section.
        Element elementDefaults = (Element) mConfig.getDocumentElement()
            .getElementsByTagName("defaults")
            .item(0);
        if (elementDefaults != null) {
            Element elementDefaultFolder = (Element) elementDefaults.getElementsByTagName("folder")
                .item(0);
            if (elementDefaultFolder != null) {
                Element elementVersioning = (Element) elementDefaultFolder.getElementsByTagName(
                    "versioning").item(0);
                if (elementVersioning != null) {
                    elementVersioning.setAttribute("type", "trashcan");
                    Node nodeParam = mConfig.createElement("param");
                    elementVersioning.appendChild(nodeParam);
                    Element elementParam = (Element) nodeParam;
                    elementParam.setAttribute("key", "cleanoutDays");
                    elementParam.setAttribute("val", "14");
                    changed = true;
                }
            }
        }

        /* Section - GUI */
        Element gui = getGuiElement();
        if (gui == null) {
            throw new OpenConfigException();
        }

        // Set user to "syncthing"
        changed = setConfigElement(gui, "user", "syncthing") || changed;

        // Initialiaze password to the API key
        changed = setConfigElement(gui,
            "password",
            BCrypt.hashpw(getApiKey(), BCrypt.gensalt(10))) || changed;
        PreferenceManager.getDefaultSharedPreferences(mContext)
            .edit()
            .putString(Constants.PREF_WEBUI_PASSWORD, getApiKey())
            .apply();

        //  Allow debug and release to run in parallel for testing purposes.
        if (Constants.isDebuggable(mContext)) {
            // Set alternative gui listen port.
            changed = setConfigElement(gui, "address", "127.0.0.1:8385") || changed;

            // Set alternative data listen port.
            Element elementOptions = (Element) mConfig.getDocumentElement()
                .getElementsByTagName("options")
                .item(0);
            if (elementOptions != null) {
                changed = setConfigElement(elementOptions,
                    "listenAddress",
                    new String[]{"tcp://:22001", "dynamic+https://relays.syncthing.net/endpoint"}) || changed;
            }
        }

        // Save changes if we made any.
        if (changed) {
            saveChanges();
        }
    }

    private String getLocalDeviceIDfromPref() {
        String localDeviceID = PreferenceManager.getDefaultSharedPreferences(mContext)
            .getString(Constants.PREF_LOCAL_DEVICE_ID, "");
        if (TextUtils.isEmpty(localDeviceID)) {
            Log.d(TAG,
                "getLocalDeviceIDfromPref: Local device ID unavailable, trying to retrieve it " + "from syncthing ...");
            try {
                localDeviceID = getLocalDeviceIDandStoreToPref();
            } catch (SyncthingRunnable.ExecutableNotFoundException e) {
                Log.e(TAG, "getLocalDeviceIDfromPref: Failed to execute syncthing core");
            }
            if (TextUtils.isEmpty(localDeviceID)) {
                Log.e(TAG, "getLocalDeviceIDfromPref: Local device ID unavailable");
            }
        }
        return localDeviceID;
    }

    private String getLocalDeviceIDandStoreToPref() throws SyncthingRunnable.ExecutableNotFoundException {
        String logOutput = new SyncthingRunnable(mContext, SyncthingRunnable.Command.deviceid).run(
            true);
        String localDeviceID = logOutput.replace("\n", "");

        // Verify that local device ID is correctly formatted.
        if (!DeviceValidator.INSTANCE.isValidDeviceId(localDeviceID)) {
            Log.w(TAG,
                "getLocalDeviceIDandStoreToPref: Syncthing core returned a bad formatted device " + "ID \"" + localDeviceID + "\"");
            return "";
        }

        // Store local device ID to pref. This saves us expensive calls to the syncthing binary
        // if we need it later.
        PreferenceManager.getDefaultSharedPreferences(mContext)
            .edit()
            .putString(Constants.PREF_LOCAL_DEVICE_ID, localDeviceID)
            .apply();
        Log.d(TAG,
            "getLocalDeviceIDandStoreToPref: Cached local device ID \"" + localDeviceID + "\"");
        return localDeviceID;
    }

    private void parseConfig() {
        if (!mConfigFile.canRead()) {
            Log.w(TAG, "Failed to open config file '" + mConfigFile + "'");
            throw new OpenConfigException();
        }
        try {
            FileInputStream inputStream = new FileInputStream(mConfigFile);
            InputStreamReader inputStreamReader = new InputStreamReader(inputStream,
                StandardCharsets.UTF_8);
            InputSource inputSource = new InputSource(inputStreamReader);
            inputSource.setEncoding("UTF-8");
            DocumentBuilderFactory dbfactory = DocumentBuilderFactory.newInstance();
            DocumentBuilder db = dbfactory.newDocumentBuilder();
            // LogV("Parsing config file '" + mConfigFile + "'");
            mConfig = db.parse(inputSource);
            inputStream.close();
            // LogV("Successfully parsed config file");
        } catch (SAXException | ParserConfigurationException | IOException e) {
            Log.w(TAG, "Failed to parse config file '" + mConfigFile + "'", e);
            throw new OpenConfigException();
        }
    }

    private String getApiKey() {
        return getGuiElement().getElementsByTagName("apikey").item(0).getTextContent();
    }

    /**
     * Updates the config file.
     * Sets ignorePerms flag to true on every folder, force enables TLS, sets the
     * username/password.
     */
    @SuppressWarnings("SdCardPath")
    private void updateIfNeeded() {
        boolean changed = false;

        /* Perform one-time migration tasks on syncthing's config file when coming from an older
        config version. */
        changed = migrateSyncthingOptions() || changed;

        /* Get refs to important config objects */
        NodeList folders = mConfig.getDocumentElement().getElementsByTagName("folder");

        /* Section - folders */
        for (int i = 0; i < folders.getLength(); i++) {
            Element r = (Element) folders.item(i);
            // Set ignorePerms attribute.
            if (!r.hasAttribute("ignorePerms") || !Boolean.parseBoolean(r.getAttribute(
                "ignorePerms"))) {
                Log.i(TAG, "Set 'ignorePerms' on folder " + r.getAttribute("id"));
                r.setAttribute("ignorePerms", Boolean.toString(true));
                changed = true;
            }

            // Set 'hashers' on the given folder.
            changed = setConfigElement(r, "hashers", "1") || changed;
        }

        /* Section - GUI */
        Element gui = getGuiElement();
        if (gui == null) {
            throw new OpenConfigException();
        }

        // Platform-specific: Force REST API and Web UI access to use TLS 1.2 or not.
        Boolean forceHttps = Constants.osSupportsTLS12();
        if (!gui.hasAttribute("tls") || Boolean.parseBoolean(gui.getAttribute("tls")) != forceHttps) {
            gui.setAttribute("tls", Boolean.toString(forceHttps));
            changed = true;
        }

        /* Section - options */
        Element options = (Element) mConfig.getDocumentElement()
            .getElementsByTagName("options")
            .item(0);
        if (options == null) {
            throw new OpenConfigException();
        }

        /* Dismiss "fsWatcherNotification" according to https://github
        .com/syncthing/syncthing-android/pull/1051 */
        NodeList childNodes = options.getChildNodes();
        for (int i = 0; i < childNodes.getLength(); i++) {
            Node node = childNodes.item(i);
            if (node.getNodeName().equals("unackedNotificationID")) {
                String notificationType = getContentOrDefault(node, "");
                switch (notificationType) {
                    case "authenticationUserAndPassword":
                    case "crAutoEnabled":
                    case "crAutoDisabled":
                    case "fsWatcherNotification":
                        Log.i(TAG,
                            "Remove found unackedNotificationID '" + notificationType + "'.");
                        options.removeChild(node);
                        changed = true;
                        break;
                }
            }
        }

        // Disable "startBrowser" because it applies to desktop environments and cannot start a
        // mobile browser app.
        changed = setConfigElement(options, "startBrowser", false) || changed;

        /**
         * Disable Syncthing's NAT feature because it causes kernel oops on some buggy kernels.
         */
        if (Constants.osHasKernelBugIssue505()) {
            Boolean natEnabledChanged = setConfigElement(options, "natEnabled", false);
            if (natEnabledChanged) {
                Log.d(TAG, "Disabling NAT option because a buggy kernel was detected.");
                changed = true;
            }
        }

        // Add the "Syncthing Camera" folder if the user consented to use the feature.
        Boolean prefEnableSyncthingCamera = PreferenceManager.getDefaultSharedPreferences(mContext)
            .getBoolean(Constants.PREF_ENABLE_SYNCTHING_CAMERA, false);
        if (prefEnableSyncthingCamera) {
            changed = addSyncthingCameraFolder() || changed;
        }

        // Save changes if we made any.
        if (changed) {
            saveChanges();
        }
    }

    /**
     * Updates syncthing options to a version specific target setting in the config file.
     * Used for one-time config migration from a lower syncthing version to the current version.
     * Enables filesystem watcher.
     * Returns if changes to the config have been made.
     */
    private boolean migrateSyncthingOptions() {
        /* Read existing config version */
        int iConfigVersion = getAttributeOrDefault(mConfig.getDocumentElement(), "version", 0);
        int iOldConfigVersion = iConfigVersion;

        /* Check if we have to do manual migration from version X to Y */
        if (iConfigVersion == 27) {
            /* fsWatcher transition */
            Log.i(TAG,
                "Migrating config version " + Integer.toString(iConfigVersion) + " to 28 ...");

            /* Enable fsWatcher for all folders */
            NodeList folders = mConfig.getDocumentElement().getElementsByTagName("folder");
            for (int i = 0; i < folders.getLength(); i++) {
                Element r = (Element) folders.item(i);

                // Enable "fsWatcherEnabled" attribute and set default delay.
                Log.i(TAG,
                    "Set 'fsWatcherEnabled', 'fsWatcherDelayS' on folder " + r.getAttribute("id"));
                r.setAttribute("fsWatcherEnabled", Boolean.toString(true));
                r.setAttribute("fsWatcherDelayS", ConfigXmlNumber.format(10.0));
            }

            /**
             * Set config version to 28 after manual config migration
             * This prevents "unackedNotificationID" getting populated
             * with the fsWatcher GUI notification.
             */
            iConfigVersion = 28;
        }

        if (iConfigVersion == iOldConfigVersion) {
            return false;
        }
        mConfig.getDocumentElement().setAttribute("version", Integer.toString(iConfigVersion));
        Log.i(TAG,
            "Old config version was " + Integer.toString(iOldConfigVersion) + ", new config " +
                "version is " + Integer.toString(
                iConfigVersion));
        return true;
    }

    private Boolean getAttributeOrDefault(final Element element,
                                          String attribute,
                                          Boolean defaultValue) {
        return element.hasAttribute(attribute) ?
            Boolean.parseBoolean(element.getAttribute(attribute)) : defaultValue;
    }

    private int getAttributeOrDefault(final Element element,
                                      String attribute,
                                      int defaultValue) {
        try {
            return element.hasAttribute(attribute) ?
                Integer.parseInt(element.getAttribute(attribute)) : defaultValue;
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private double getAttributeOrDefault(final Element element,
                                         String attribute,
                                         double defaultValue) {
        try {
            return element.hasAttribute(attribute) ?
                Double.parseDouble(element.getAttribute(attribute)) : defaultValue;
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private String getAttributeOrDefault(final Element element,
                                         String attribute,
                                         String defaultValue) {
        return element.hasAttribute(attribute) ? element.getAttribute(attribute) : defaultValue;
    }

    private List<String> getContentList(Element parent, String tagName) {
        NodeList nodes = parent.getElementsByTagName(tagName);
        List<String> values = new ArrayList<>();
        for (int i = 0; i < nodes.getLength(); i++) {
            String value = nodes.item(i).getTextContent().trim();
            if (!value.isEmpty()) {
                values.add(value);
            }
        }
        return values;
    }

    private Boolean getContentOrDefault(final Node node, Boolean defaultValue) {
        return (node == null) ? defaultValue : Boolean.parseBoolean(node.getTextContent());
    }

    private int getContentOrDefault(final Node node, int defaultValue) {
        try {
            return (node == null) ? defaultValue : Integer.parseInt(node.getTextContent());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private double getContentOrDefault(final Node node, double defaultValue) {
        try {
            return (node == null) ? defaultValue : Double.parseDouble(node.getTextContent());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private String getContentOrDefault(final Node node, String defaultValue) {
        return (node == null) ? defaultValue : node.getTextContent();
    }

    private static String nonEmptyOrDefault(String value, String fallback) {
        return (value == null || value.isEmpty()) ? fallback : value;
    }

    private static String nonBlankOrDefault(String value, String fallback) {
        return (value == null || value.trim().isEmpty()) ? fallback : value;
    }

    public List<FolderConfigDto> getFolders() {
        String localDeviceID = getLocalDeviceIDfromPref();
        List<FolderConfigDto> folders = new ArrayList<>();

        // Prevent enumerating "<folder>" tags below "<default>" nodes by enumerating child nodes
        // manually.
        NodeList childNodes = mConfig.getDocumentElement().getChildNodes();
        for (int i = 0; i < childNodes.getLength(); i++) {
            Node node = childNodes.item(i);
            if (node.getNodeType() != Node.ELEMENT_NODE || !node.getNodeName().equals("folder")) {
                continue;
            }
            Element r = (Element) node;
            String id = getAttributeOrDefault(r, "id", "");
            String group = getAttributeOrDefault(r, "group", "");
            String label = getAttributeOrDefault(r, "label", "");

            String path = getAttributeOrDefault(r, "path", "");
            if (path.equals("~") || path.startsWith("~/")) {
                path = FileUtils.getSyncthingTildeAbsolutePath() + path.substring(1);
            }

            String type = nonEmptyOrDefault(
                getAttributeOrDefault(r, "type", Constants.FOLDER_TYPE_SEND_RECEIVE),
                Constants.FOLDER_TYPE_SEND_RECEIVE);
            boolean autoNormalize = getAttributeOrDefault(r, "autoNormalize", true);
            double fsWatcherDelayS = getAttributeOrDefault(r, "fsWatcherDelayS", 10.0);
            double fsWatcherTimeoutS = getAttributeOrDefault(r, "fsWatcherTimeoutS", 0.0);
            boolean fsWatcherEnabled = getAttributeOrDefault(r, "fsWatcherEnabled", true);
            boolean ignorePerms = getAttributeOrDefault(r, "ignorePerms", true);
            int rescanIntervalS = getAttributeOrDefault(r, "rescanIntervalS", 3600);

            int copiers = getContentOrDefault(r.getElementsByTagName("copiers").item(0), 0);
            int hashers = getContentOrDefault(r.getElementsByTagName("hashers").item(0), 0);
            String order = nonEmptyOrDefault(
                getContentOrDefault(r.getElementsByTagName("order").item(0), "random"),
                "random");
            boolean paused = getContentOrDefault(r.getElementsByTagName("paused").item(0), false);
            boolean ignoreDelete = getContentOrDefault(r.getElementsByTagName("ignoreDelete")
                .item(0), false);
            int pullerMaxPendingKiB = getContentOrDefault(r.getElementsByTagName(
                "pullerMaxPendingKiB").item(0), 0);
            int scanProgressIntervalS = getContentOrDefault(r.getElementsByTagName(
                "scanProgressIntervalS").item(0), 0);
            int pullerPauseS = getContentOrDefault(r.getElementsByTagName("pullerPauseS")
                .item(0), 0);
            double pullerDelayS = getContentOrDefault(r.getElementsByTagName("pullerDelayS")
                .item(0), 1.0);
            boolean disableSparseFiles = getContentOrDefault(r.getElementsByTagName(
                "disableSparseFiles").item(0), false);
            String markerName = nonEmptyOrDefault(
                getContentOrDefault(r.getElementsByTagName("markerName").item(0),
                    Constants.FILENAME_STFOLDER),
                Constants.FILENAME_STFOLDER);
            boolean copyOwnershipFromParent = getContentOrDefault(r.getElementsByTagName(
                "copyOwnershipFromParent").item(0), false);
            int modTimeWindowS = getContentOrDefault(r.getElementsByTagName("modTimeWindowS")
                .item(0), 0);
            String blockPullOrder = nonEmptyOrDefault(
                getContentOrDefault(r.getElementsByTagName("blockPullOrder").item(0), "standard"),
                "standard");
            boolean disableFsync = getContentOrDefault(r.getElementsByTagName("disableFsync")
                .item(0), false);
            int maxConcurrentWrites = getContentOrDefault(r.getElementsByTagName(
                "maxConcurrentWrites").item(0), 16);
            int maxConflicts = getContentOrDefault(r.getElementsByTagName("maxConflicts")
                .item(0), 10);
            String copyRangeMethod = nonEmptyOrDefault(
                getContentOrDefault(r.getElementsByTagName("copyRangeMethod").item(0), "standard"),
                "standard");
            boolean caseSensitiveFS = getContentOrDefault(r.getElementsByTagName("caseSensitiveFS")
                .item(0), false);
            boolean syncOwnership = getContentOrDefault(r.getElementsByTagName("syncOwnership")
                .item(0), false);
            boolean sendOwnership = getContentOrDefault(r.getElementsByTagName("sendOwnership")
                .item(0), false);
            boolean syncXattrs = getContentOrDefault(r.getElementsByTagName("syncXattrs").item(0),
                false);
            boolean sendXattrs = getContentOrDefault(r.getElementsByTagName("sendXattrs").item(0),
                false);
            boolean blockIndexing = getContentOrDefault(r.getElementsByTagName("blockIndexing")
                .item(0), true);
            boolean junctionsAsDirs = getContentOrDefault(r.getElementsByTagName("junctionsAsDirs")
                .item(0), false);
            String filesystemType = nonEmptyOrDefault(
                getContentOrDefault(r.getElementsByTagName("filesystemType").item(0), "basic"),
                "basic");

            XattrFilterDto xattrFilter = new XattrFilterDto(Collections.emptyList(), 1024, 4096);
            Element elementXattrFilter = (Element) r.getElementsByTagName("xattrFilter").item(0);
            if (elementXattrFilter != null) {
                int maxSingleEntrySize = getContentOrDefault(elementXattrFilter.getElementsByTagName(
                    "maxSingleEntrySize").item(0), 1024);
                int maxTotalSize = getContentOrDefault(elementXattrFilter.getElementsByTagName(
                    "maxTotalSize").item(0), 4096);
                List<XattrFilterEntryDto> entryList = new ArrayList<>();
                NodeList entries = elementXattrFilter.getElementsByTagName("entry");
                for (int j = 0; j < entries.getLength(); j++) {
                    Element elementEntry = (Element) entries.item(j);
                    String match = getAttributeOrDefault(elementEntry, "match", "");
                    boolean permit = getAttributeOrDefault(elementEntry, "permit", false);
                    entryList.add(new XattrFilterEntryDto(match, permit));
                }
                xattrFilter = new XattrFilterDto(entryList, maxSingleEntrySize, maxTotalSize);
            }

            // Devices (deduplicate by deviceID, keeping last occurrence like legacy Folder.addDevice).
            Map<String, FolderDeviceDto> devicesById = new LinkedHashMap<>();
            NodeList nodeDevices = r.getElementsByTagName("device");
            for (int j = 0; j < nodeDevices.getLength(); j++) {
                Element elementDevice = (Element) nodeDevices.item(j);
                String deviceId = getAttributeOrDefault(elementDevice, "id", "");

                // Exclude self.
                if (!deviceId.isEmpty() && !deviceId.equals(localDeviceID)) {
                    String introducedBy = getAttributeOrDefault(elementDevice, "introducedBy", "");
                    String encryptionPassword = getContentOrDefault(
                        elementDevice.getElementsByTagName("encryptionPassword").item(0), "");
                    devicesById.put(
                        deviceId,
                        new FolderDeviceDto(deviceId, introducedBy, encryptionPassword));
                }
            }

            // MinDiskFree
            double minDiskFreeValue = 1.0;
            String minDiskFreeUnit = "%";
            Element elementMinDiskFree = (Element) r.getElementsByTagName("minDiskFree").item(0);
            if (elementMinDiskFree != null) {
                minDiskFreeUnit = nonEmptyOrDefault(
                    getAttributeOrDefault(elementMinDiskFree, "unit", "%"), "%");
                minDiskFreeValue = getContentOrDefault(elementMinDiskFree, 1.0);
            }
            MinDiskFreeDto minDiskFree = new MinDiskFreeDto(minDiskFreeValue, minDiskFreeUnit);

            // Versioning
            String versioningType = "";
            int cleanupIntervalS = 3600;
            String fsPath = "";
            String fsType = "basic";
            Map<String, String> versioningParams = Collections.emptyMap();
            Element elementVersioning = (Element) r.getElementsByTagName("versioning").item(0);
            if (elementVersioning != null) {
                versioningType = getAttributeOrDefault(elementVersioning, "type", "");
                cleanupIntervalS = getContentOrDefault(elementVersioning.getElementsByTagName(
                    "cleanupIntervalS").item(0), 3600);
                fsPath = getContentOrDefault(elementVersioning.getElementsByTagName(
                    "fsPath").item(0), "");
                fsType = nonEmptyOrDefault(
                    getContentOrDefault(elementVersioning.getElementsByTagName("fsType").item(0),
                        "basic"),
                    "basic");
                if (!versioningType.isEmpty()) {
                    versioningParams = new LinkedHashMap<>();
                    NodeList nodeVersioningParam = elementVersioning.getElementsByTagName("param");
                    for (int j = 0; j < nodeVersioningParam.getLength(); j++) {
                        Element elementVersioningParam = (Element) nodeVersioningParam.item(j);
                        versioningParams.put(
                            getAttributeOrDefault(elementVersioningParam, "key", ""),
                            getAttributeOrDefault(elementVersioningParam, "val", ""));
                    }
                }
            }
            VersioningDto versioning = new VersioningDto(
                versioningType, versioningParams, cleanupIntervalS, fsPath, fsType);

            folders.add(new FolderConfigDto(
                id,
                label,
                filesystemType,
                path,
                type,
                new ArrayList<>(devicesById.values()),
                group,
                rescanIntervalS,
                fsWatcherEnabled,
                fsWatcherDelayS,
                fsWatcherTimeoutS,
                ignorePerms,
                autoNormalize,
                minDiskFree,
                versioning,
                copiers,
                pullerMaxPendingKiB,
                hashers,
                order,
                ignoreDelete,
                scanProgressIntervalS,
                pullerPauseS,
                pullerDelayS,
                maxConflicts,
                disableSparseFiles,
                paused,
                markerName,
                copyOwnershipFromParent,
                modTimeWindowS,
                maxConcurrentWrites,
                disableFsync,
                blockPullOrder,
                copyRangeMethod,
                caseSensitiveFS,
                junctionsAsDirs,
                syncOwnership,
                sendOwnership,
                syncXattrs,
                sendXattrs,
                blockIndexing,
                xattrFilter
            ));
        }
        Collections.sort(folders, FOLDERS_COMPARATOR);
        return folders;
    }

    public void addFolder(final FolderConfigDto folder) {
        Log.d(TAG, "addFolder: folder.id=" + folder.getId());
        Node nodeConfig = mConfig.getDocumentElement();
        Node nodeFolder = mConfig.createElement("folder");
        nodeConfig.appendChild(nodeFolder);
        Element elementFolder = (Element) nodeFolder;
        elementFolder.setAttribute("id", folder.getId());
        updateFolder(folder);
    }

    public void updateFolder(final FolderConfigDto folder) {
        String localDeviceID = getLocalDeviceIDfromPref();
        NodeList childNodes = mConfig.getDocumentElement().getChildNodes();
        for (int i = 0; i < childNodes.getLength(); i++) {
            Node node = childNodes.item(i);
            if (node.getNodeType() != Node.ELEMENT_NODE || !"folder".equals(node.getNodeName())) {
                continue;
            }
            Element r = (Element) node;
            if (folder.getId().equals(getAttributeOrDefault(r, "id", ""))) {
                // Found folder node to update.
                r.setAttribute("group", folder.getGroup());
                r.setAttribute("label", folder.getLabel());
                r.setAttribute("path", folder.getPath());
                r.setAttribute("type", folder.getType());
                r.setAttribute("autoNormalize", Boolean.toString(folder.getAutoNormalize()));
                r.setAttribute("fsWatcherDelayS", ConfigXmlNumber.format(folder.getFsWatcherDelayS()));
                r.setAttribute("fsWatcherTimeoutS",
                    ConfigXmlNumber.format(folder.getFsWatcherTimeoutS()));
                r.setAttribute("fsWatcherEnabled", Boolean.toString(folder.getFsWatcherEnabled()));
                r.setAttribute("ignorePerms", Boolean.toString(folder.getIgnorePerms()));
                r.setAttribute("rescanIntervalS", Integer.toString(folder.getRescanIntervalS()));

                setConfigElement(r, "copiers", Integer.toString(folder.getCopiers()));
                setConfigElement(r, "hashers", Integer.toString(folder.getHashers()));
                setConfigElement(r, "order", folder.getOrder());
                setConfigElement(r, "paused", folder.getPaused());
                setConfigElement(r, "ignoreDelete", folder.getIgnoreDelete());
                setConfigElement(r,
                    "pullerMaxPendingKiB",
                    Integer.toString(folder.getPullerMaxPendingKiB()));
                setConfigElement(r,
                    "scanProgressIntervalS",
                    Integer.toString(folder.getScanProgressIntervalS()));
                setConfigElement(r, "pullerPauseS", Integer.toString(folder.getPullerPauseS()));
                setConfigElement(r, "pullerDelayS", ConfigXmlNumber.format(folder.getPullerDelayS()));
                setConfigElement(r, "disableSparseFiles", folder.getDisableSparseFiles());
                setConfigElement(r, "markerName", folder.getMarkerName());
                setConfigElement(r, "copyOwnershipFromParent", folder.getCopyOwnershipFromParent());
                setConfigElement(r, "modTimeWindowS", Integer.toString(folder.getModTimeWindowS()));
                setConfigElement(r, "blockPullOrder", folder.getBlockPullOrder());
                setConfigElement(r, "disableFsync", folder.getDisableFsync());
                setConfigElement(r,
                    "maxConcurrentWrites",
                    Integer.toString(folder.getMaxConcurrentWrites()));
                setConfigElement(r, "maxConflicts", Integer.toString(folder.getMaxConflicts()));
                setConfigElement(r, "copyRangeMethod", folder.getCopyRangeMethod());
                setConfigElement(r, "caseSensitiveFS", folder.getCaseSensitiveFS());
                setConfigElement(r, "syncOwnership", folder.getSyncOwnership());
                setConfigElement(r, "sendOwnership", folder.getSendOwnership());
                setConfigElement(r, "syncXattrs", folder.getSyncXattrs());
                setConfigElement(r, "sendXattrs", folder.getSendXattrs());
                setConfigElement(r, "blockIndexing", folder.getBlockIndexing());
                setConfigElement(r, "junctionsAsDirs", folder.getJunctionsAsDirs());
                setConfigElement(r, "filesystemType", folder.getFilesystemType());

                Element elementXattrFilter = (Element) r.getElementsByTagName("xattrFilter")
                    .item(0);
                if (elementXattrFilter != null) {
                    removeChildElementFromTextNode(r, elementXattrFilter);
                }
                XattrFilterDto xattrFilter = folder.getXattrFilter();
                elementXattrFilter = mConfig.createElement("xattrFilter");
                r.appendChild(elementXattrFilter);
                setConfigElement(elementXattrFilter,
                    "maxSingleEntrySize",
                    Integer.toString(xattrFilter.getMaxSingleEntrySize()));
                setConfigElement(elementXattrFilter,
                    "maxTotalSize",
                    Integer.toString(xattrFilter.getMaxTotalSize()));
                for (XattrFilterEntryDto entry : xattrFilter.getEntries()) {
                    Element elementEntry = mConfig.createElement("entry");
                    elementXattrFilter.appendChild(elementEntry);
                    elementEntry.setAttribute("match", entry.getMatch());
                    elementEntry.setAttribute("permit", Boolean.toString(entry.getPermit()));
                }

                // Update devices that share this folder.
                // Pass 1: Remove all devices below that folder in XML except the local device.
                boolean hasLocalDeviceInXml = false;
                NodeList nodeDevices = r.getElementsByTagName("device");
                for (int j = nodeDevices.getLength() - 1; j >= 0; j--) {
                    Element elementDevice = (Element) nodeDevices.item(j);
                    String existingDeviceId = getAttributeOrDefault(elementDevice, "id", "");
                    if (existingDeviceId.equals(localDeviceID)) {
                        hasLocalDeviceInXml = true;
                    } else {
                        Log.d(TAG,
                            "updateFolder: nodeDevices: Removing deviceID=" + existingDeviceId);
                        removeChildElementFromTextNode(r, elementDevice);
                    }
                }

                // Pass 2: Deduplicate (last wins) and add devices below that folder from the DTO.
                Map<String, FolderDeviceDto> devicesById = new LinkedHashMap<>();
                for (FolderDeviceDto device : folder.getDevices()) {
                    if (device.getDeviceID().isEmpty()) {
                        continue;
                    }
                    if (hasLocalDeviceInXml && device.getDeviceID().equals(localDeviceID)) {
                        continue;
                    }
                    devicesById.put(device.getDeviceID(), device);
                }
                for (FolderDeviceDto device : devicesById.values()) {
                    Log.d(TAG, "updateFolder: nodeDevices: Adding deviceID=" + device.getDeviceID());
                    Node nodeDevice = mConfig.createElement("device");
                    r.appendChild(nodeDevice);
                    Element elementDevice = (Element) nodeDevice;
                    elementDevice.setAttribute("id", device.getDeviceID());
                    elementDevice.setAttribute("introducedBy", device.getIntroducedBy());
                    setConfigElement(elementDevice,
                        "encryptionPassword",
                        device.getEncryptionPassword());
                }

                // minDiskFree
                Element elementMinDiskFree = (Element) r.getElementsByTagName("minDiskFree")
                    .item(0);
                if (elementMinDiskFree != null) {
                    Log.d(TAG, "updateFolder: nodeMinDiskFree: Removing minDiskFree node");
                    removeChildElementFromTextNode(r, elementMinDiskFree);
                }
                MinDiskFreeDto minDiskFree = folder.getMinDiskFree();
                Node nodeMinDiskFree = mConfig.createElement("minDiskFree");
                r.appendChild(nodeMinDiskFree);
                elementMinDiskFree = (Element) nodeMinDiskFree;
                elementMinDiskFree.setAttribute("unit", minDiskFree.getUnit());
                setConfigElement(r,
                    "minDiskFree",
                    ConfigXmlNumber.format(minDiskFree.getValue()));

                // Versioning
                Element elementVersioning = (Element) r.getElementsByTagName("versioning").item(0);
                if (elementVersioning != null) {
                    Log.d(TAG, "updateFolder: nodeVersioning: Removing versioning node");
                    removeChildElementFromTextNode(r, elementVersioning);
                }
                VersioningDto versioning = folder.getVersioning();
                Node nodeVersioning = mConfig.createElement("versioning");
                r.appendChild(nodeVersioning);
                elementVersioning = (Element) nodeVersioning;
                if (!versioning.getType().isEmpty()) {
                    elementVersioning.setAttribute("type", versioning.getType());
                    setConfigElement(elementVersioning,
                        "cleanupIntervalS",
                        Integer.toString(versioning.getCleanupIntervalS()));
                    setConfigElement(elementVersioning, "fsPath", versioning.getFsPath());
                    setConfigElement(elementVersioning, "fsType", versioning.getFsType());
                    for (Map.Entry<String, String> param : versioning.getParams().entrySet()) {
                        Log.d(TAG,
                            "updateFolder: nodeVersioning: Adding param key=" + param.getKey() +
                                ", val=" + param.getValue());
                        Node nodeParam = mConfig.createElement("param");
                        elementVersioning.appendChild(nodeParam);
                        Element elementParam = (Element) nodeParam;
                        elementParam.setAttribute("key", param.getKey());
                        elementParam.setAttribute("val", param.getValue());
                    }
                }

                break;
            }
        }
    }

    public void removeFolder(String folderId) {
        NodeList childNodes = mConfig.getDocumentElement().getChildNodes();
        for (int i = childNodes.getLength() - 1; i >= 0; i--) {
            Node node = childNodes.item(i);
            if (node.getNodeType() != Node.ELEMENT_NODE || !"folder".equals(node.getNodeName())) {
                continue;
            }
            Element r = (Element) node;
            if (folderId.equals(getAttributeOrDefault(r, "id", ""))) {
                Log.d(TAG, "removeFolder: Removing folder node, folderId=" + folderId);
                removeChildElementFromTextNode((Element) r.getParentNode(), r);
                break;
            }
        }
    }

    /**
     * Updates {@code <paused>} on direct child {@code <folder>} and {@code <device>} elements
     * in a single pass, ignoring nested tags such as {@code <defaults><folder>} or
     * {@code <folder><device>}.
     *
     * @return {@code true} if at least one element's value changed.
     */
    public boolean applyPausedStates(
            Map<String, Boolean> folderPauses,
            Map<String, Boolean> devicePauses) {
        boolean changed = false;
        NodeList childNodes = mConfig.getDocumentElement().getChildNodes();
        for (int i = 0; i < childNodes.getLength(); i++) {
            Node node = childNodes.item(i);
            String nodeName = node.getNodeName();
            if ("folder".equals(nodeName) && folderPauses != null && !folderPauses.isEmpty()) {
                Element element = (Element) node;
                String id = getAttributeOrDefault(element, "id", "");
                Boolean paused = folderPauses.get(id);
                if (paused != null) {
                    changed = setConfigElement(element, "paused", paused) || changed;
                }
            } else if ("device".equals(nodeName) && devicePauses != null && !devicePauses.isEmpty()) {
                Element element = (Element) node;
                String id = getAttributeOrDefault(element, "id", "");
                Boolean paused = devicePauses.get(id);
                if (paused != null) {
                    changed = setConfigElement(element, "paused", paused) || changed;
                }
            }
        }
        return changed;
    }

    /**
     * Updates {@code <versioning><cleanupIntervalS>} on direct child {@code <folder>} elements
     * in a single pass, only when a direct child {@code <versioning>} element exists and has a
     * non-empty {@code type} attribute.
     *
     * @return {@code true} if at least one element's value changed.
     */
    public boolean applyVersioningCleanupIntervals(Map<String, Integer> folderIntervals) {
        if (folderIntervals == null || folderIntervals.isEmpty()) {
            return false;
        }
        boolean changed = false;
        NodeList childNodes = mConfig.getDocumentElement().getChildNodes();
        for (int i = 0; i < childNodes.getLength(); i++) {
            Node node = childNodes.item(i);
            if (node.getNodeType() != Node.ELEMENT_NODE || !"folder".equals(node.getNodeName())) {
                continue;
            }
            Element folderElement = (Element) node;
            String id = getAttributeOrDefault(folderElement, "id", "");
            Integer interval = folderIntervals.get(id);
            if (interval == null) {
                continue;
            }
            Element versioningElement = null;
            NodeList folderChildren = folderElement.getChildNodes();
            for (int j = 0; j < folderChildren.getLength(); j++) {
                Node child = folderChildren.item(j);
                if (child.getNodeType() == Node.ELEMENT_NODE && "versioning".equals(child.getNodeName())) {
                    versioningElement = (Element) child;
                    break;
                }
            }
            if (versioningElement == null) {
                continue;
            }
            String versioningType = getAttributeOrDefault(versioningElement, "type", "");
            if (versioningType.trim().isEmpty()) {
                continue;
            }
            Element cleanupElement = null;
            NodeList versioningChildren = versioningElement.getChildNodes();
            for (int j = 0; j < versioningChildren.getLength(); j++) {
                Node child = versioningChildren.item(j);
                if (child.getNodeType() == Node.ELEMENT_NODE && "cleanupIntervalS".equals(child.getNodeName())) {
                    cleanupElement = (Element) child;
                    break;
                }
            }
            String intervalText = Integer.toString(interval);
            if (cleanupElement == null) {
                cleanupElement = mConfig.createElement("cleanupIntervalS");
                cleanupElement.setTextContent(intervalText);
                versioningElement.appendChild(cleanupElement);
                changed = true;
            } else if (!intervalText.equals(cleanupElement.getTextContent())) {
                cleanupElement.setTextContent(intervalText);
                changed = true;
            }
        }
        return changed;
    }

    public List<DeviceConfigDto> getDevices(boolean includeLocal) {
        String localDeviceID = includeLocal ? "" : getLocalDeviceIDfromPref();
        List<DeviceConfigDto> devices = new ArrayList<>();

        // Prevent enumerating "<device>" tags below "<defaults>", "<folder>" nodes by
        // enumerating child nodes manually.
        NodeList childNodes = mConfig.getDocumentElement().getChildNodes();
        for (int i = 0; i < childNodes.getLength(); i++) {
            Node node = childNodes.item(i);
            if (node.getNodeType() != Node.ELEMENT_NODE || !node.getNodeName().equals("device")) {
                continue;
            }
            Element r = (Element) node;
            String compression = nonBlankOrDefault(
                getAttributeOrDefault(r, "compression", "metadata"), "metadata");
            String certName = getAttributeOrDefault(r, "certName", "");
            String group = getAttributeOrDefault(r, "group", "");
            String deviceID = getAttributeOrDefault(r, "id", "");
            String introducedBy = getAttributeOrDefault(r, "introducedBy", "");
            boolean introducer = getAttributeOrDefault(r, "introducer", false);
            boolean skipIntroductionRemovals = r.hasAttribute("skipIntroductionRemovals")
                ? getAttributeOrDefault(r, "skipIntroductionRemovals", false)
                : getContentOrDefault(r.getElementsByTagName(
                    "skipIntroductionRemovals").item(0), false);
            String name = getAttributeOrDefault(r, "name", "");
            boolean autoAcceptFolders = getContentOrDefault(r.getElementsByTagName(
                "autoAcceptFolders").item(0), false);
            int maxRecvKbps = getContentOrDefault(r.getElementsByTagName("maxRecvKbps").item(0), 0);
            int maxSendKbps = getContentOrDefault(r.getElementsByTagName("maxSendKbps").item(0), 0);
            int maxRequestKiB = getContentOrDefault(r.getElementsByTagName("maxRequestKiB")
                .item(0), 0);
            int remoteGUIPort = getContentOrDefault(r.getElementsByTagName("remoteGUIPort")
                .item(0), 0);
            boolean paused = getContentOrDefault(r.getElementsByTagName("paused").item(0), false);
            boolean untrusted = getContentOrDefault(r.getElementsByTagName("untrusted").item(0),
                false);
            int numConnections = getContentOrDefault(r.getElementsByTagName("numConnections")
                .item(0), 0);

            List<String> addresses = new ArrayList<>();
            NodeList nodeAddresses = r.getElementsByTagName("address");
            for (int j = 0; j < nodeAddresses.getLength(); j++) {
                addresses.add(getContentOrDefault(nodeAddresses.item(j), ""));
            }

            List<String> allowedNetworks = new ArrayList<>();
            NodeList nodeAllowedNetworks = r.getElementsByTagName("allowedNetwork");
            for (int j = 0; j < nodeAllowedNetworks.getLength(); j++) {
                allowedNetworks.add(getContentOrDefault(nodeAllowedNetworks.item(j), ""));
            }

            List<IgnoredFolderDto> ignoredFolders = new ArrayList<>();
            NodeList nodeIgnoredFolders = r.getElementsByTagName("ignoredFolder");
            for (int j = 0; j < nodeIgnoredFolders.getLength(); j++) {
                Element elementIgnoredFolder = (Element) nodeIgnoredFolders.item(j);
                ignoredFolders.add(new IgnoredFolderDto(
                    getAttributeOrDefault(elementIgnoredFolder, "id", ""),
                    getAttributeOrDefault(elementIgnoredFolder, "label", ""),
                    getAttributeOrDefault(elementIgnoredFolder, "time", "")));
            }

            // Exclude self if requested.
            boolean isLocalDevice = !deviceID.isEmpty() && deviceID.equals(localDeviceID);
            if (includeLocal || !isLocalDevice) {
                devices.add(new DeviceConfigDto(
                    deviceID,
                    name,
                    addresses,
                    compression,
                    certName,
                    introducer,
                    skipIntroductionRemovals,
                    introducedBy,
                    paused,
                    allowedNetworks,
                    autoAcceptFolders,
                    maxSendKbps,
                    maxRecvKbps,
                    ignoredFolders,
                    maxRequestKiB,
                    untrusted,
                    remoteGUIPort,
                    numConnections,
                    group
                ));
            }
        }
        Collections.sort(devices, DEVICES_COMPARATOR);
        return devices;
    }

    /**
     * Adds or updates a device identified by its device ID.
     */
    public void updateDevice(final DeviceConfigDto device) {
        NodeList childNodes;
        boolean deviceExists = false;

        // Prevent enumerating "<device>" tags below "<folder>" nodes by enumerating child nodes
        // manually.
        childNodes = mConfig.getDocumentElement().getChildNodes();
        for (int i = 0; i < childNodes.getLength(); i++) {
            Node node = childNodes.item(i);
            if (node.getNodeType() == Node.ELEMENT_NODE && node.getNodeName().equals("device")) {
                Element r = (Element) node;
                if (device.getDeviceID().equals(getAttributeOrDefault(r, "id", ""))) {
                    deviceExists = true;
                    break;
                }
            }
        }

        // If the device does not exist in config, add it.
        if (!deviceExists) {
            Log.d(TAG,
                "updateDevice: [addDevice] Adding deviceID='" + device.getDeviceID() + "' to config ...");
            Node nodeConfig = mConfig.getDocumentElement();
            Node nodeDevice = mConfig.createElement("device");
            nodeConfig.appendChild(nodeDevice);
            Element elementDevice = (Element) nodeDevice;
            elementDevice.setAttribute("id", device.getDeviceID());
        }

        // Prevent enumerating "<device>" tags below "<folder>" nodes by enumerating child nodes
        // manually.
        childNodes = mConfig.getDocumentElement().getChildNodes();
        for (int i = 0; i < childNodes.getLength(); i++) {
            Node node = childNodes.item(i);
            if (node.getNodeType() == Node.ELEMENT_NODE && node.getNodeName().equals("device")) {
                Element r = (Element) node;
                if (device.getDeviceID().equals(getAttributeOrDefault(r, "id", ""))) {
                    // Found device to update.
                    r.setAttribute("compression",
                        nonBlankOrDefault(device.getCompression(), "metadata"));
                    r.setAttribute("certName", device.getCertName());
                    r.setAttribute("group", device.getGroup());
                    r.setAttribute("introducedBy", device.getIntroducedBy());
                    r.setAttribute("introducer", Boolean.toString(device.getIntroducer()));
                    r.setAttribute("skipIntroductionRemovals",
                        Boolean.toString(device.getSkipIntroductionRemovals()));
                    r.setAttribute("name", device.getName());

                    // Clean up legacy <skipIntroductionRemovals> child element if present.
                    NodeList legacySkipNodes = r.getElementsByTagName("skipIntroductionRemovals");
                    for (int j = legacySkipNodes.getLength() - 1; j >= 0; j--) {
                        Element legacyNode = (Element) legacySkipNodes.item(j);
                        removeChildElementFromTextNode((Element) legacyNode.getParentNode(), legacyNode);
                    }

                    setConfigElement(r, "autoAcceptFolders", device.getAutoAcceptFolders());
                    setConfigElement(r, "paused", device.getPaused());
                    setConfigElement(r, "untrusted", device.getUntrusted());
                    setConfigElement(r, "numConnections", Integer.toString(device.getNumConnections()));
                    setConfigElement(r, "maxRecvKbps", Integer.toString(device.getMaxRecvKbps()));
                    setConfigElement(r, "maxSendKbps", Integer.toString(device.getMaxSendKbps()));
                    setConfigElement(r, "maxRequestKiB", Integer.toString(device.getMaxRequestKiB()));
                    setConfigElement(r, "remoteGUIPort", Integer.toString(device.getRemoteGUIPort()));

                    // Addresses
                    NodeList nodeAddresses = r.getElementsByTagName("address");
                    for (int j = nodeAddresses.getLength() - 1; j >= 0; j--) {
                        Element elementAddress = (Element) nodeAddresses.item(j);
                        Log.d(TAG,
                            "updateDevice: nodeAddresses: Removing address=" + getContentOrDefault(
                                elementAddress, ""));
                        removeChildElementFromTextNode(r, elementAddress);
                    }
                    for (String address : device.getAddresses()) {
                        Log.d(TAG, "updateDevice: nodeAddresses: Adding address=" + address);
                        Node nodeAddress = mConfig.createElement("address");
                        r.appendChild(nodeAddress);
                        ((Element) nodeAddress).setTextContent(address);
                    }

                    // Allowed Networks
                    NodeList nodeAllowedNetworks = r.getElementsByTagName("allowedNetwork");
                    for (int j = nodeAllowedNetworks.getLength() - 1; j >= 0; j--) {
                        Element elementAllowedNetwork = (Element) nodeAllowedNetworks.item(j);
                        Log.d(TAG,
                            "updateDevice: nodeAllowedNetworks: Removing allowedNetwork=" + getContentOrDefault(
                                elementAllowedNetwork, ""));
                        removeChildElementFromTextNode(r, elementAllowedNetwork);
                    }
                    for (String allowedNetwork : device.getAllowedNetworks()) {
                        Log.d(TAG,
                            "updateDevice: nodeAllowedNetworks: Adding allowedNetwork=" + allowedNetwork);
                        Node nodeAllowedNetwork = mConfig.createElement("allowedNetwork");
                        r.appendChild(nodeAllowedNetwork);
                        ((Element) nodeAllowedNetwork).setTextContent(allowedNetwork);
                    }

                    // Ignored Folders
                    NodeList nodeIgnoredFolders = r.getElementsByTagName("ignoredFolder");
                    for (int j = nodeIgnoredFolders.getLength() - 1; j >= 0; j--) {
                        Element elementIgnoredFolder = (Element) nodeIgnoredFolders.item(j);
                        removeChildElementFromTextNode(
                            (Element) elementIgnoredFolder.getParentNode(),
                            elementIgnoredFolder);
                    }
                    for (IgnoredFolderDto ignoredFolder : device.getIgnoredFolders()) {
                        Element elementIgnoredFolder = mConfig.createElement("ignoredFolder");
                        elementIgnoredFolder.setAttribute("id", ignoredFolder.getId());
                        elementIgnoredFolder.setAttribute("label", ignoredFolder.getLabel());
                        elementIgnoredFolder.setAttribute("time", ignoredFolder.getTime());
                        r.appendChild(elementIgnoredFolder);
                    }

                    break;
                }
            }
        }
    }

    public void removeDevice(String deviceID) {
        // Prevent enumerating "<device>" tags below "<folder>" nodes by enumerating child nodes
        // manually.
        // 1. Delete root <device id="...">
        NodeList childNodes = mConfig.getDocumentElement().getChildNodes();
        for (int i = childNodes.getLength() - 1; i >= 0; i--) {
            Node node = childNodes.item(i);
            if (node.getNodeName().equals("device")) {
                Element r = (Element) node;
                if (deviceID.equals(getAttributeOrDefault(r, "id", ""))) {
                    Log.d(TAG, "removeDevice: Removing device node, deviceID=" + deviceID);
                    removeChildElementFromTextNode((Element) r.getParentNode(), r);
                    break;
                }
            }
        }

        // 2. Remove <device id="..."> links inside all <folder>
        NodeList folders = mConfig.getDocumentElement().getElementsByTagName("folder");
        for (int i = 0; i < folders.getLength(); i++) {
            Element folderElement = (Element) folders.item(i);
            NodeList folderDevices = folderElement.getElementsByTagName("device");
            for (int j = folderDevices.getLength() - 1; j >= 0; j--) {
                Element deviceNode = (Element) folderDevices.item(j);
                if (deviceID.equals(getAttributeOrDefault(deviceNode, "id", ""))) {
                    removeChildElementFromTextNode((Element) deviceNode.getParentNode(), deviceNode);
                }
            }
        }
    }

    public GuiConfigDto getGui() {
        Element elementGui = (Element) mConfig.getDocumentElement()
            .getElementsByTagName("gui")
            .item(0);
        GuiConfigDto defaults = GuiConfigDto.DEFAULT;
        if (elementGui == null) {
            Log.e(TAG, "getGui: elementGui == null. Returning defaults.");
            return defaults;
        }

        boolean enabled = getAttributeOrDefault(elementGui, "enabled", defaults.getEnabled());
        boolean useTLS = getAttributeOrDefault(elementGui, "tls", defaults.getUseTLS());
        boolean debugging = getAttributeOrDefault(elementGui, "debugging", defaults.getDebugging());
        boolean sendBasicAuthPrompt = getAttributeOrDefault(elementGui,
            "sendBasicAuthPrompt",
            defaults.getSendBasicAuthPrompt());

        String address = nonEmptyOrDefault(
            getContentOrDefault(elementGui.getElementsByTagName("address").item(0),
                defaults.getAddress()),
            defaults.getAddress());
        String unixSocketPermissions = getContentOrDefault(elementGui.getElementsByTagName(
            "unixSocketPermissions").item(0), defaults.getUnixSocketPermissions());
        String user = getContentOrDefault(elementGui.getElementsByTagName("user").item(0),
            defaults.getUser());
        String password = getContentOrDefault(elementGui.getElementsByTagName("password").item(0),
            "");
        String authMode = getContentOrDefault(elementGui.getElementsByTagName("authMode").item(0),
            defaults.getAuthMode());
        boolean metricsWithoutAuth = getContentOrDefault(elementGui.getElementsByTagName(
            "metricsWithoutAuth").item(0), defaults.getMetricsWithoutAuth());
        String apiKey = getContentOrDefault(elementGui.getElementsByTagName("apikey").item(0), "");
        String theme = nonEmptyOrDefault(
            getContentOrDefault(elementGui.getElementsByTagName("theme").item(0),
                defaults.getTheme()),
            defaults.getTheme());
        boolean insecureAdminAccess = getContentOrDefault(elementGui.getElementsByTagName(
            "insecureAdminAccess").item(0), defaults.getInsecureAdminAccess());
        boolean insecureAllowFrameLoading = getContentOrDefault(elementGui.getElementsByTagName(
            "insecureAllowFrameLoading").item(0), defaults.getInsecureAllowFrameLoading());
        boolean insecureSkipHostcheck = getContentOrDefault(elementGui.getElementsByTagName(
            "insecureSkipHostcheck").item(0), defaults.getInsecureSkipHostcheck());
        int sessionCookieDurationS = getContentOrDefault(elementGui.getElementsByTagName(
            "sessionCookieDurationS").item(0), defaults.getSessionCookieDurationS());
        String sessionCookiePath = nonEmptyOrDefault(
            getContentOrDefault(elementGui.getElementsByTagName("sessionCookiePath").item(0),
                defaults.getSessionCookiePath()),
            defaults.getSessionCookiePath());

        return new GuiConfigDto(
            enabled,
            address,
            unixSocketPermissions,
            user,
            password,
            authMode,
            useTLS,
            apiKey,
            insecureAdminAccess,
            theme,
            debugging,
            insecureSkipHostcheck,
            insecureAllowFrameLoading,
            sendBasicAuthPrompt,
            metricsWithoutAuth,
            sessionCookieDurationS,
            sessionCookiePath
        );
    }

    public OptionsConfigDto getOptions() {
        Element elementOptions = (Element) mConfig.getDocumentElement()
            .getElementsByTagName("options")
            .item(0);
        OptionsConfigDto defaults = OptionsConfigDto.DEFAULT;
        if (elementOptions == null) {
            Log.e(TAG, "getOptions: elementOptions == null. Returning defaults.");
            return defaults;
        }

        List<String> listenAddresses = getContentList(elementOptions, "listenAddress");
        if (listenAddresses.isEmpty()) {
            listenAddresses = defaults.getListenAddresses();
        }
        List<String> globalAnnounceServers = getContentList(elementOptions, "globalAnnounceServer");
        if (globalAnnounceServers.isEmpty()) {
            globalAnnounceServers = defaults.getGlobalAnnounceServers();
        }
        boolean globalAnnounceEnabled = getContentOrDefault(elementOptions.getElementsByTagName(
            "globalAnnounceEnabled").item(0), defaults.getGlobalAnnounceEnabled());
        boolean localAnnounceEnabled = getContentOrDefault(elementOptions.getElementsByTagName(
            "localAnnounceEnabled").item(0), defaults.getLocalAnnounceEnabled());
        int localAnnouncePort = getContentOrDefault(elementOptions.getElementsByTagName(
            "localAnnouncePort").item(0), defaults.getLocalAnnouncePort());
        String localAnnounceMCAddr = nonEmptyOrDefault(
            getContentOrDefault(elementOptions.getElementsByTagName("localAnnounceMCAddr").item(0),
                ""),
            defaults.getLocalAnnounceMCAddr());
        int maxSendKbps = getContentOrDefault(elementOptions.getElementsByTagName("maxSendKbps")
            .item(0), defaults.getMaxSendKbps());
        int maxRecvKbps = getContentOrDefault(elementOptions.getElementsByTagName("maxRecvKbps")
            .item(0), defaults.getMaxRecvKbps());
        int reconnectionIntervalS = getContentOrDefault(elementOptions.getElementsByTagName(
            "reconnectionIntervalS").item(0), defaults.getReconnectionIntervalS());
        boolean relaysEnabled = getContentOrDefault(elementOptions.getElementsByTagName(
            "relaysEnabled").item(0), defaults.getRelaysEnabled());
        int relayReconnectIntervalM = getContentOrDefault(elementOptions.getElementsByTagName(
            "relayReconnectIntervalM").item(0), defaults.getRelayReconnectIntervalM());
        boolean startBrowser = getContentOrDefault(elementOptions.getElementsByTagName(
            "startBrowser").item(0), defaults.getStartBrowser());
        boolean natEnabled = getContentOrDefault(elementOptions.getElementsByTagName("natEnabled")
            .item(0), defaults.getNatEnabled());
        int natLeaseMinutes = getContentOrDefault(elementOptions.getElementsByTagName(
            "natLeaseMinutes").item(0), defaults.getNatLeaseMinutes());
        int natRenewalMinutes = getContentOrDefault(elementOptions.getElementsByTagName(
            "natRenewalMinutes").item(0), defaults.getNatRenewalMinutes());
        int natTimeoutSeconds = getContentOrDefault(elementOptions.getElementsByTagName(
            "natTimeoutSeconds").item(0), defaults.getNatTimeoutSeconds());
        int urAccepted = getContentOrDefault(elementOptions.getElementsByTagName("urAccepted")
            .item(0), defaults.getUrAccepted());
        int urSeen = getContentOrDefault(elementOptions.getElementsByTagName("urSeen").item(0),
            defaults.getUrSeen());
        String urUniqueId = getContentOrDefault(elementOptions.getElementsByTagName("urUniqueID")
            .item(0), "");
        String urURL = nonEmptyOrDefault(
            getContentOrDefault(elementOptions.getElementsByTagName("urURL").item(0),
                defaults.getUrURL()),
            defaults.getUrURL());
        int urInitialDelayS = getContentOrDefault(elementOptions.getElementsByTagName(
            "urInitialDelayS").item(0), defaults.getUrInitialDelayS());
        int autoUpgradeIntervalH = getContentOrDefault(elementOptions.getElementsByTagName(
            "autoUpgradeIntervalH").item(0), defaults.getAutoUpgradeIntervalH());
        boolean upgradeToPreReleases = getContentOrDefault(elementOptions.getElementsByTagName(
            "upgradeToPreReleases").item(0), defaults.getUpgradeToPreReleases());
        int keepTemporariesH = getContentOrDefault(elementOptions.getElementsByTagName(
            "keepTemporariesH").item(0), defaults.getKeepTemporariesH());
        int progressUpdateIntervalS = getContentOrDefault(elementOptions.getElementsByTagName(
            "progressUpdateIntervalS").item(0), defaults.getProgressUpdateIntervalS());
        boolean limitBandwidthInLan = getContentOrDefault(elementOptions.getElementsByTagName(
            "limitBandwidthInLan").item(0), defaults.getLimitBandwidthInLan());
        MinDiskFreeDto minHomeDiskFree = defaults.getMinHomeDiskFree();
        Element elementMinHomeDiskFree = (Element) elementOptions.getElementsByTagName(
            "minHomeDiskFree").item(0);
        if (elementMinHomeDiskFree != null) {
            String unit = nonEmptyOrDefault(
                getAttributeOrDefault(elementMinHomeDiskFree, "unit", "%"), "%");
            double value = getContentOrDefault(elementMinHomeDiskFree, 1.0);
            minHomeDiskFree = new MinDiskFreeDto(value, unit);
        }
        String releasesURL = nonEmptyOrDefault(
            getContentOrDefault(elementOptions.getElementsByTagName("releasesURL").item(0),
                defaults.getReleasesURL()),
            defaults.getReleasesURL());
        List<String> alwaysLocalNets = getContentList(elementOptions, "alwaysLocalNet");
        boolean overwriteRemoteDeviceNamesOnConnect =
            getContentOrDefault(elementOptions.getElementsByTagName(
                    "overwriteRemoteDeviceNamesOnConnect").item(0),
                defaults.getOverwriteRemoteDeviceNamesOnConnect());
        int tempIndexMinBlocks = getContentOrDefault(elementOptions.getElementsByTagName(
            "tempIndexMinBlocks").item(0), defaults.getTempIndexMinBlocks());
        List<String> unackedNotificationIDs = getContentList(elementOptions, "unackedNotificationID");
        int trafficClass = getContentOrDefault(elementOptions.getElementsByTagName(
            "trafficClass").item(0), defaults.getTrafficClass());
        boolean setLowPriority = getContentOrDefault(elementOptions.getElementsByTagName(
            "setLowPriority").item(0), defaults.getSetLowPriority());
        int maxFolderConcurrency = getContentOrDefault(elementOptions.getElementsByTagName(
            "maxFolderConcurrency").item(0), defaults.getMaxFolderConcurrency());
        String crURL = nonEmptyOrDefault(
            getContentOrDefault(elementOptions.getElementsByTagName("crashReportingURL").item(0),
                defaults.getCrURL()),
            defaults.getCrURL());
        boolean crashReportingEnabled = getContentOrDefault(elementOptions.getElementsByTagName(
            "crashReportingEnabled").item(0), defaults.getCrashReportingEnabled());
        int stunKeepaliveStartS = getContentOrDefault(elementOptions.getElementsByTagName(
            "stunKeepaliveStartS").item(0), defaults.getStunKeepaliveStartS());
        int stunKeepaliveMinS = getContentOrDefault(elementOptions.getElementsByTagName(
            "stunKeepaliveMinS").item(0), defaults.getStunKeepaliveMinS());
        List<String> stunServers = getContentList(elementOptions, "stunServer");
        if (stunServers.isEmpty()) {
            stunServers = defaults.getStunServers();
        }
        int maxConcurrentIncomingRequestKiB =
            getContentOrDefault(elementOptions.getElementsByTagName(
                    "maxConcurrentIncomingRequestKiB").item(0),
                defaults.getMaxConcurrentIncomingRequestKiB());
        boolean announceLANAddresses = getContentOrDefault(elementOptions.getElementsByTagName(
            "announceLANAddresses").item(0), defaults.getAnnounceLANAddresses());
        boolean sendFullIndexOnUpgrade = getContentOrDefault(elementOptions.getElementsByTagName(
            "sendFullIndexOnUpgrade").item(0), defaults.getSendFullIndexOnUpgrade());
        List<String> featureFlags = getContentList(elementOptions, "featureFlag");
        boolean auditEnabled = getContentOrDefault(elementOptions.getElementsByTagName(
            "auditEnabled").item(0), defaults.getAuditEnabled());
        String auditFile = getContentOrDefault(elementOptions.getElementsByTagName("auditFile")
            .item(0), defaults.getAuditFile());
        int connectionLimitEnough = getContentOrDefault(elementOptions.getElementsByTagName(
            "connectionLimitEnough").item(0), defaults.getConnectionLimitEnough());
        int connectionLimitMax = getContentOrDefault(elementOptions.getElementsByTagName(
            "connectionLimitMax").item(0), defaults.getConnectionLimitMax());
        int connectionPriorityTcpLan = getContentOrDefault(elementOptions.getElementsByTagName(
            "connectionPriorityTcpLan").item(0), defaults.getConnectionPriorityTcpLan());
        int connectionPriorityQuicLan = getContentOrDefault(elementOptions.getElementsByTagName(
            "connectionPriorityQuicLan").item(0), defaults.getConnectionPriorityQuicLan());
        int connectionPriorityTcpWan = getContentOrDefault(elementOptions.getElementsByTagName(
            "connectionPriorityTcpWan").item(0), defaults.getConnectionPriorityTcpWan());
        int connectionPriorityQuicWan = getContentOrDefault(elementOptions.getElementsByTagName(
            "connectionPriorityQuicWan").item(0), defaults.getConnectionPriorityQuicWan());
        int connectionPriorityRelay = getContentOrDefault(elementOptions.getElementsByTagName(
            "connectionPriorityRelay").item(0), defaults.getConnectionPriorityRelay());
        int connectionPriorityUpgradeThreshold =
            getContentOrDefault(elementOptions.getElementsByTagName(
                    "connectionPriorityUpgradeThreshold").item(0),
                defaults.getConnectionPriorityUpgradeThreshold());

        return new OptionsConfigDto(
            listenAddresses,
            globalAnnounceServers,
            globalAnnounceEnabled,
            localAnnounceEnabled,
            localAnnouncePort,
            localAnnounceMCAddr,
            maxSendKbps,
            maxRecvKbps,
            reconnectionIntervalS,
            relaysEnabled,
            relayReconnectIntervalM,
            startBrowser,
            natEnabled,
            natLeaseMinutes,
            natRenewalMinutes,
            natTimeoutSeconds,
            urAccepted,
            urSeen,
            urUniqueId,
            urURL,
            urInitialDelayS,
            autoUpgradeIntervalH,
            upgradeToPreReleases,
            keepTemporariesH,
            progressUpdateIntervalS,
            limitBandwidthInLan,
            minHomeDiskFree,
            releasesURL,
            alwaysLocalNets,
            overwriteRemoteDeviceNamesOnConnect,
            tempIndexMinBlocks,
            unackedNotificationIDs,
            trafficClass,
            setLowPriority,
            maxFolderConcurrency,
            crURL,
            crashReportingEnabled,
            stunKeepaliveStartS,
            stunKeepaliveMinS,
            stunServers,
            maxConcurrentIncomingRequestKiB,
            announceLANAddresses,
            sendFullIndexOnUpgrade,
            featureFlags,
            auditEnabled,
            auditFile,
            connectionLimitEnough,
            connectionLimitMax,
            connectionPriorityTcpLan,
            connectionPriorityQuicLan,
            connectionPriorityTcpWan,
            connectionPriorityQuicWan,
            connectionPriorityRelay,
            connectionPriorityUpgradeThreshold
        );
    }

    public boolean patchOptions(final PatchOptionsConfigDto patch) {
        Element elementOptions = (Element) mConfig.getDocumentElement()
            .getElementsByTagName("options")
            .item(0);
        if (elementOptions == null) {
            Log.e(TAG, "patchOptions: elementOptions == null");
            throw new IllegalStateException("Missing <options> element in config.xml");
        }

        boolean changed = false;
        if (patch.getListenAddresses() != null) {
            changed = setConfigElement(
                elementOptions,
                "listenAddress",
                patch.getListenAddresses().toArray(new String[0])
            );
        }
        if (patch.getGlobalAnnounceServers() != null) {
            changed = setConfigElement(
                elementOptions,
                "globalAnnounceServer",
                patch.getGlobalAnnounceServers().toArray(new String[0])
            ) || changed;
        }
        if (patch.getGlobalAnnounceEnabled() != null) {
            changed = setConfigElement(
                elementOptions,
                "globalAnnounceEnabled",
                patch.getGlobalAnnounceEnabled()
            ) || changed;
        }
        if (patch.getLocalAnnounceEnabled() != null) {
            changed = setConfigElement(
                elementOptions,
                "localAnnounceEnabled",
                patch.getLocalAnnounceEnabled()
            ) || changed;
        }
        if (patch.getMaxSendKbps() != null) {
            changed = setConfigElement(
                elementOptions,
                "maxSendKbps",
                Integer.toString(patch.getMaxSendKbps())
            ) || changed;
        }
        if (patch.getMaxRecvKbps() != null) {
            changed = setConfigElement(
                elementOptions,
                "maxRecvKbps",
                Integer.toString(patch.getMaxRecvKbps())
            ) || changed;
        }
        if (patch.getRelaysEnabled() != null) {
            changed = setConfigElement(
                elementOptions,
                "relaysEnabled",
                patch.getRelaysEnabled()
            ) || changed;
        }
        if (patch.getNatEnabled() != null) {
            changed = setConfigElement(
                elementOptions,
                "natEnabled",
                patch.getNatEnabled()
            ) || changed;
        }
        if (patch.getUrAccepted() != null) {
            changed = setConfigElement(
                elementOptions,
                "urAccepted",
                Integer.toString(patch.getUrAccepted())
            ) || changed;
        }
        if (patch.getCrashReportingEnabled() != null) {
            changed = setConfigElement(
                elementOptions,
                "crashReportingEnabled",
                patch.getCrashReportingEnabled()
            ) || changed;
        }
        return changed;
    }

    public boolean patchGui(final PatchGuiConfigDto patch) {
        Element elementGui = getGuiElement();
        if (elementGui == null) {
            Log.e(TAG, "patchGui: elementGui == null");
            throw new IllegalStateException("Missing <gui> element in config.xml");
        }

        boolean changed = false;
        if (patch.getAddress() != null) {
            changed = setConfigElement(elementGui, "address", patch.getAddress());
        }
        if (patch.getUser() != null) {
            changed = setConfigElement(elementGui, "user", patch.getUser()) || changed;
        }
        if (patch.getPassword() != null) {
            changed = setConfigElement(elementGui, "password", patch.getPassword()) || changed;
        }
        if (patch.getTheme() != null) {
            changed = setConfigElement(elementGui, "theme", patch.getTheme()) || changed;
        }
        return changed;
    }

    public boolean patchDevice(final String deviceId, final PatchDeviceConfigDto patch) {
        NodeList childNodes = mConfig.getDocumentElement().getChildNodes();
        for (int i = 0; i < childNodes.getLength(); i++) {
            Node node = childNodes.item(i);
            if (!node.getNodeName().equals("device")) {
                continue;
            }
            Element elementDevice = (Element) node;
            if (!deviceId.equals(getAttributeOrDefault(elementDevice, "id", ""))) {
                continue;
            }

            boolean changed = false;
            if (patch.getName() != null) {
                String currentName = getAttributeOrDefault(elementDevice, "name", "");
                if (!patch.getName().equals(currentName)) {
                    elementDevice.setAttribute("name", patch.getName());
                    changed = true;
                }
            }
            if (patch.getPaused() != null) {
                changed = setConfigElement(elementDevice, "paused", patch.getPaused()) || changed;
            }
            if (patch.getIgnoredFolders() != null) {
                List<IgnoredFolderDto> nextIgnored = patch.getIgnoredFolders();
                NodeList existingNodes = elementDevice.getElementsByTagName("ignoredFolder");
                boolean ignoredChanged = existingNodes.getLength() != nextIgnored.size();
                if (!ignoredChanged) {
                    for (int j = 0; j < nextIgnored.size(); j++) {
                        Element existing = (Element) existingNodes.item(j);
                        IgnoredFolderDto desired = nextIgnored.get(j);
                        if (!getAttributeOrDefault(existing, "id", "").equals(desired.getId())
                                || !getAttributeOrDefault(existing, "label", "").equals(desired.getLabel())
                                || !getAttributeOrDefault(existing, "time", "").equals(desired.getTime())) {
                            ignoredChanged = true;
                            break;
                        }
                    }
                }
                if (ignoredChanged) {
                    for (int j = existingNodes.getLength() - 1; j >= 0; j--) {
                        Element existing = (Element) existingNodes.item(j);
                        removeChildElementFromTextNode((Element) existing.getParentNode(), existing);
                    }
                    for (IgnoredFolderDto ignoredFolder : nextIgnored) {
                        Element elementIgnoredFolder = mConfig.createElement("ignoredFolder");
                        elementIgnoredFolder.setAttribute("id", ignoredFolder.getId());
                        elementIgnoredFolder.setAttribute("label", ignoredFolder.getLabel());
                        elementIgnoredFolder.setAttribute("time", ignoredFolder.getTime());
                        elementDevice.appendChild(elementIgnoredFolder);
                    }
                    changed = true;
                }
            }
            return changed;
        }
        throw new IllegalStateException("Device not found in config.xml: " + deviceId);
    }

    /**
     * If an indented child element is removed, whitespace and line break will be left by
     * Element.removeChild().
     * See https://stackoverflow.com/questions/14255064/removechild-how-to-remove-indent-too
     */
    private void removeChildElementFromTextNode(Element parentElement, Element childElement) {
        Node prev = childElement.getPreviousSibling();
        if (prev != null && prev.getNodeType() == Node.TEXT_NODE && prev.getNodeValue()
            .trim()
            .length() == 0) {
            parentElement.removeChild(prev);
        }
        parentElement.removeChild(childElement);
    }

    private boolean setConfigElement(Element parent, String tagName, Boolean newValue) {
        return setConfigElement(parent, tagName, Boolean.toString(newValue));
    }

    private boolean setConfigElement(Element parent, String tagName, String textContent) {
        if (textContent == null) {
            textContent = "";
        }
        Node element = parent.getElementsByTagName(tagName).item(0);
        if (element == null) {
            element = mConfig.createElement(tagName);
            parent.appendChild(element);
        }
        if (!textContent.equals(element.getTextContent())) {
            element.setTextContent(textContent);
            return true;
        }
        return false;
    }

    private boolean setConfigElement(Element parent, String tagName, String[] textArray) {
        NodeList existingNodes = parent.getElementsByTagName(tagName);
        List<Node> toRemove = new ArrayList<>();
        for (int i = 0; i < existingNodes.getLength(); i++) {
            Node node = existingNodes.item(i);
            if (node.getParentNode() == parent) {
                toRemove.add(node);
            }
        }
        for (Node node : toRemove) {
            parent.removeChild(node);
        }
        for (String text : textArray) {
            Element newElement = mConfig.createElement(tagName);
            newElement.setTextContent(text);
            parent.appendChild(newElement);
        }
        return (!toRemove.isEmpty() || textArray.length > 0);
    }

    private Element getGuiElement() {
        return (Element) mConfig.getDocumentElement().getElementsByTagName("gui").item(0);
    }

    /**
     * Set device model name as device name for Syncthing.
     * We need to iterate through XML nodes manually, as mConfig.getDocumentElement() will also
     * return nested elements inside folder element. We have to check that we only rename the
     * device corresponding to the local device ID.
     * Returns if changes to the config have been made.
     */
    private boolean changeLocalDeviceName(String localDeviceID) {
        NodeList childNodes = mConfig.getDocumentElement().getChildNodes();
        for (int i = 0; i < childNodes.getLength(); i++) {
            Node node = childNodes.item(i);
            if (node.getNodeName().equals("device")) {
                if (((Element) node).getAttribute("id").equals(localDeviceID)) {
                    Log.i(TAG,
                        "changeLocalDeviceName: Rename device ID " + localDeviceID + " to " + Build.MODEL);
                    ((Element) node).setAttribute("name", Build.MODEL);
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Adds a new folder pointing to the app-specific "Syncthing Camera"
     * directory if it hasn't been added to the config yet.
     * Returns if changes to the config have been made.
     */
    private boolean addSyncthingCameraFolder() {
        // LogV("addSyncthingCameraFolder: Examining config if folder already exists ...");
        NodeList nodeFolders = mConfig.getDocumentElement().getElementsByTagName("folder");
        Boolean folderAlreadyPresentInConfig = false;
        for (int i = 0; i < nodeFolders.getLength(); i++) {
            Element r = (Element) nodeFolders.item(i);
            String folderId = getAttributeOrDefault(r, "id", "");
            if (!TextUtils.isEmpty(folderId) && folderId.equals(Constants.syncthingCameraFolderId)) {
                folderAlreadyPresentInConfig = true;
                break;
            }
        }
        if (folderAlreadyPresentInConfig) {
            // LogV("addSyncthingCameraFolder: Folder [" + Constants.syncthingCameraFolderId + "]
            // already present in config.");
            return false;
        }

        // Get app specific directory, e.g.
        // "/storage/emulated/0/Android/media/[PACKAGE_NAME]/Pictures".
        File storageDir = FileUtils.getExternalFilesDir(mContext,
            ExternalStorageDirType.INT_MEDIA,
            Environment.DIRECTORY_PICTURES);
        if (storageDir == null) {
            Log.e(TAG, "addSyncthingCameraFolder: storageDir == null");
            return false;
        }

        // Prepare folder DTO.
        VersioningDto versioning = new VersioningDto(
            "trashcan",
            Collections.singletonMap("cleanoutDays", Integer.toString(14)),
            3600,
            "",
            "basic");
        FolderConfigDto folder = CreateFolderConfigDtoKt.toFolderConfigDto(
            new CreateFolderConfigDto(
                Constants.syncthingCameraFolderId,
                storageDir.getAbsolutePath(),
                mContext.getString(R.string.default_syncthing_camera_folder_label),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                versioning,
                null
            ));

        // Add folder to config.
        LogV("addSyncthingCameraFolder: Adding folder to config [" + folder.getPath() + "]");
        addFolder(folder);
        return true;
    }

    /**
     * Writes updated mConfig back to file, logging any failure.
     */
    public void saveChanges() {
        try {
            saveChangesOrThrow();
        } catch (IOException e) {
            Log.w(TAG, "Failed to save updated config file", e);
        }
    }

    /**
     * Atomically writes updated mConfig back to file, deleting the temp file and throwing
     * {@link IOException} on any failure so callers never observe a silently lost write or a
     * truncated config file.
     */
    public void saveChangesOrThrow() throws IOException {
        synchronized (FILE_LOCK) {
            if (!mConfigFile.canWrite()) {
                throw new IOException("Cannot write config file: " + mConfigFile);
            }

            Log.i(TAG, "Saving config file");
            File configTempFile = Constants.getConfigTempFile(mContext);
            try {
                // Prepare Object-to-XML transform in memory before touching disk.
                TransformerFactory transformerFactory = TransformerFactory.newInstance();
                Transformer transformer = transformerFactory.newTransformer();
                transformer.setOutputProperty(OutputKeys.METHOD, "xml");
                transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-16");
                transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes");
                transformer.setOutputProperty(OutputKeys.INDENT, "yes");
                transformer.setOutputProperty("{http://xml.apache.org/xslt}indent-amount", "4");

                ByteArrayOutputStream byteArrayOutputStream = new ByteArrayOutputStream();
                StreamResult streamResult = new StreamResult(new OutputStreamWriter(
                    byteArrayOutputStream,
                    StandardCharsets.UTF_8));
                transformer.transform(new DOMSource(mConfig), streamResult);
                byte[] outputBytes = byteArrayOutputStream.toByteArray();

                try (FileOutputStream fileOutputStream = new FileOutputStream(configTempFile)) {
                    fileOutputStream.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>".getBytes(
                        StandardCharsets.UTF_8));
                    fileOutputStream.write(outputBytes);
                    fileOutputStream.flush();
                    fileOutputStream.getFD().sync();
                }

                if (!configTempFile.renameTo(mConfigFile)) {
                    // Fallback for platforms where renameTo() refuses to overwrite an existing
                    // target (e.g. Windows JVM unit tests): move the original to a backup file
                    // instead of deleting it, and restore it if the second rename fails.
                    File backupFile = new File(mConfigFile.getParentFile(),
                        mConfigFile.getName() + ".bak");
                    if (backupFile.exists()) {
                        backupFile.delete();
                    }
                    boolean movedOriginal = mConfigFile.exists() && mConfigFile.renameTo(backupFile);
                    if (mConfigFile.exists() && !movedOriginal) {
                        throw new IOException("Failed to replace config file " + mConfigFile);
                    }
                    if (!configTempFile.renameTo(mConfigFile)) {
                        if (movedOriginal) {
                            backupFile.renameTo(mConfigFile);
                        }
                        throw new IOException("Failed to rename temporary config file "
                            + configTempFile + " to " + mConfigFile);
                    }
                    if (movedOriginal) {
                        backupFile.delete();
                    }
                }
            } catch (TransformerException e) {
                configTempFile.delete();
                throw new IOException("Failed to transform config XML", e);
            } catch (IOException e) {
                if (mConfigFile.exists()) {
                    configTempFile.delete();
                }
                throw e;
            }
        }
    }

    private void LogV(String logMessage) {
        if (ENABLE_VERBOSE_LOG) {
            Log.v(TAG, logMessage);
        }
    }
}
