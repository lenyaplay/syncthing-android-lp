package com.nutomic.syncthingandroid.views;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.text.TextUtils;
// import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.preference.PreferenceManager;

import com.nutomic.syncthingandroid.R;
import com.nutomic.syncthingandroid.http.retrofit.SyncStatusRepository;
import com.nutomic.syncthingandroid.http.retrofit.SyncthingClientHolder;
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto;
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto;
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderDeviceDto;
import com.nutomic.syncthingandroid.model.Connection;
import com.nutomic.syncthingandroid.service.Constants;
import com.nutomic.syncthingandroid.util.Util;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static android.view.View.GONE;
import static android.view.View.VISIBLE;

/**
 * Generates item views for device items.
 */
public class DevicesAdapter extends ArrayAdapter<DeviceConfigDto> {

    private static final String TAG = "DevicesAdapter";

    /**
     * If (incoming_bits_per_second + outgoing_bits_per_second) top the threshold,
     * we'll assume syncing state for the device reporting that data throughput.
     */
    private static final long ACTIVE_SYNC_BITS_PER_SECOND_THRESHOLD = 50 * 1024 * 8;

    private final Context mContext;
    private final SyncthingClientHolder mClientHolder;
    private final SyncStatusRepository mSyncStatusRepository;
    private Map<String, List<String>> mSharedFoldersByDevice = Collections.emptyMap();

    public DevicesAdapter(
            Context context,
            SyncthingClientHolder clientHolder,
            SyncStatusRepository syncStatusRepository) {
        super(context, 0);
        mContext = context;
        mClientHolder = clientHolder;
        mSyncStatusRepository = syncStatusRepository;
    }

    public void setFolders(List<FolderConfigDto> folders) {
        if (folders == null || folders.isEmpty()) {
            mSharedFoldersByDevice = Collections.emptyMap();
            return;
        }
        Map<String, List<String>> map = new HashMap<>();
        for (FolderConfigDto folder : folders) {
            String displayName = TextUtils.isEmpty(folder.getLabel())
                    ? folder.getId()
                    : folder.getLabel();
            for (FolderDeviceDto sharedDevice : folder.getDevices()) {
                String deviceId = sharedDevice.getDeviceID();
                List<String> list = map.get(deviceId);
                if (list == null) {
                    list = new ArrayList<>();
                    map.put(deviceId, list);
                }
                list.add(displayName);
            }
        }
        mSharedFoldersByDevice = map;
    }

    static class ViewHolder {
        TextView name;
        TextView lastSeen;
        TextView sharedFoldersTitle;
        TextView sharedFolders;
        ProgressBar progressBar;
        TextView status;
        TextView bandwidthUpDown;
        View rateInOutView;
    }

    @Override
    @NonNull
    public View getView(int position, View convertView, @NonNull ViewGroup parent) {
        ViewHolder holder;

        if (convertView == null) {
            convertView = LayoutInflater.from(mContext).inflate(R.layout.item_device_list, parent, false);

            holder = new ViewHolder();
            holder.name = convertView.findViewById(R.id.name);
            holder.lastSeen = convertView.findViewById(R.id.lastSeen);
            holder.sharedFoldersTitle = convertView.findViewById(R.id.sharedFoldersTitle);
            holder.sharedFolders = convertView.findViewById(R.id.sharedFolders);
            holder.progressBar = convertView.findViewById(R.id.progressBar);
            holder.status = convertView.findViewById(R.id.status);
            holder.bandwidthUpDown = convertView.findViewById(R.id.bandwidthUpDown);
            holder.rateInOutView = convertView.findViewById(R.id.rateInOutContainer);

            convertView.setTag(holder);
        } else {
            holder = (ViewHolder) convertView.getTag();
        }

        DeviceConfigDto device = getItem(position);
        holder.name.setText(device.getDisplayName());

        updateDeviceStatusView(holder, device);

        return convertView;
    }

    @SuppressLint("SetTextI18n")
    private void updateDeviceStatusView(ViewHolder holder, DeviceConfigDto device) {
        SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(mContext);
        String deviceLastSeen = sharedPreferences.getString(
            Constants.PREF_CACHE_DEVICE_LASTSEEN_PREFIX + device.getDeviceID(), ""
        );
        final String TIMESTAMP_NEVER_SEEN = "1970-01-01T00:00:00Z";
        holder.lastSeen.setText(mContext.getString(R.string.device_last_seen,
                TextUtils.isEmpty(deviceLastSeen) || deviceLastSeen.equals(TIMESTAMP_NEVER_SEEN) ?
                        mContext.getString(R.string.device_last_seen_never) : Util.formatDateTime(deviceLastSeen))
        );

        List<String> sharedFolders = mSharedFoldersByDevice.get(device.getDeviceID());
        if (sharedFolders == null || sharedFolders.isEmpty()) {
            holder.sharedFoldersTitle.setText(R.string.device_state_unused);
            holder.sharedFolders.setVisibility(GONE);
        } else {
            holder.sharedFoldersTitle.setText(R.string.shared_folders_title_colon);
            holder.sharedFolders.setVisibility(VISIBLE);
            holder.sharedFolders.setText("\u2022 " + TextUtils.join("\n\u2022 ", sharedFolders));
        }

        if (device.getPaused()) {
            holder.progressBar.setVisibility(GONE);
            holder.rateInOutView.setVisibility(GONE);
            holder.status.setVisibility(VISIBLE);
            holder.status.setText(R.string.device_paused);
            holder.status.setTextColor(ContextCompat.getColor(getContext(), R.color.text_purple));
            return;
        }

        if (mClientHolder == null || !mClientHolder.isOnline()) {
            // Syncthing is not running.
            holder.progressBar.setVisibility(GONE);
            holder.rateInOutView.setVisibility(GONE);
            holder.status.setText(R.string.device_disconnected);
            holder.status.setTextColor(ContextCompat.getColor(getContext(), R.color.text_red));
            return;
        }

        final Connection conn = mSyncStatusRepository.getRemoteDeviceStatusOrFetch(device.getDeviceID());
        final int completion = mSyncStatusRepository.getRemoteDeviceCompletion(device.getDeviceID());
        final double needBytes = mSyncStatusRepository.getRemoteDeviceNeedBytes(device.getDeviceID());

        if (conn.connected) {
            holder.status.setVisibility(VISIBLE);

            String bandwidthUpDownText = "\u21f5 ";     // down+up arrow
            bandwidthUpDownText += mContext.getString(R.string.download_title);
            bandwidthUpDownText += " \u02c5 ";          // down arrow
            bandwidthUpDownText += Util.readableTransferRate(getContext(), conn.inBits);
            bandwidthUpDownText += " \u2022 ";          // dot
            bandwidthUpDownText += mContext.getString(R.string.upload_title);
            bandwidthUpDownText += " \u02c4 ";          // up arrow
            bandwidthUpDownText += Util.readableTransferRate(getContext(), conn.outBits);
            holder.bandwidthUpDown.setText(bandwidthUpDownText);
            holder.rateInOutView.setVisibility(VISIBLE);

            Boolean syncingState = !(completion == 100);
            holder.progressBar.setVisibility(syncingState ? VISIBLE : GONE);
            if (!syncingState) {
                /**
                 * UI polish - We distinguish the following cases:
                 * a) conn.completion == 100 because of the model init assignment, data transmission ongoing.
                 * b) conn.completion == 100 because of a finished sync, no data transmission.
                 */
                if ((conn.inBits + conn.outBits) >= ACTIVE_SYNC_BITS_PER_SECOND_THRESHOLD) {
                    // case a) device_syncing
                    holder.status.setText(R.string.state_syncing_general);
                    holder.status.setTextColor(ContextCompat.getColor(getContext(), R.color.text_blue));
                } else {
                    // case b) device_up_to_date
                    holder.status.setText(R.string.device_up_to_date);
                    holder.status.setTextColor(ContextCompat.getColor(getContext(), R.color.text_green));
                }
            } else {
                holder.progressBar.setProgress(completion);
                holder.status.setText(
                        mContext.getString(R.string.device_syncing_percent_bytes,
                                completion,
                                Util.readableFileSize(getContext(), needBytes)
                        )
                );
                holder.status.setTextColor(ContextCompat.getColor(getContext(), R.color.text_blue));
            }
            return;
        }

        // !conn.connected
        holder.progressBar.setVisibility(GONE);
        holder.rateInOutView.setVisibility(GONE);
        holder.status.setVisibility(VISIBLE);
        if (needBytes == 0) {
            holder.status.setText(R.string.device_disconnected);
        } else {
            holder.status.setText(
                    mContext.getString(R.string.device_disconnected_not_synced,
                            Util.readableFileSize(getContext(), needBytes)
                    )
            );
        }
        holder.status.setTextColor(ContextCompat.getColor(getContext(), R.color.text_red));
    }
}
