package ru.anton2319.vpnoverssh.data.utils;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import ru.anton2319.vpnoverssh.R;
import ru.anton2319.vpnoverssh.data.AppInfo;

public class AppInfoAdapter extends RecyclerView.Adapter<AppInfoAdapter.ViewHolder> {

    private final List<AppInfo> fullList;
    private List<AppInfo> appInfoList;
    private Set<String> selectedApps = new HashSet<>();

    private String nameQuery = "";
    private boolean onlyIncluded = false;

    public AppInfoAdapter(List<AppInfo> appInfoList) {
        this.fullList = new ArrayList<>(appInfoList);
        this.appInfoList = new ArrayList<>(appInfoList);
    }

    @NonNull
    @Override
    public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View view = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_app_info, parent, false);
        return new ViewHolder(view);
    }

    @Override
    public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
        AppInfo appInfo = appInfoList.get(position);
        holder.humanName.setText(appInfo.getHumanName());
        holder.appName.setText(appInfo.getPackageName());
        holder.appIcon.setImageDrawable(appInfo.getIcon());

        holder.itemView.setActivated(selectedApps.contains(appInfo.getPackageName()));
        holder.itemView.setOnClickListener(v -> {
            int pos = holder.getBindingAdapterPosition();
            if (pos == RecyclerView.NO_POSITION) {
                return;
            }
            AppInfo clicked = appInfoList.get(pos);
            if (selectedApps.contains(clicked.getPackageName())) {
                selectedApps.remove(clicked.getPackageName());
            } else {
                selectedApps.add(clicked.getPackageName());
            }
            if (onlyIncluded) {
                // Un-included apps must drop out of the filtered view immediately.
                applyFilter();
            } else {
                notifyItemChanged(pos);
            }
        });
    }

    @Override
    public int getItemCount() {
        return appInfoList.size();
    }

    public static class ViewHolder extends RecyclerView.ViewHolder {
        TextView humanName;
        TextView appName;
        ImageView appIcon;

        public ViewHolder(View itemView) {
            super(itemView);
            humanName = itemView.findViewById(R.id.appName); // ID of TextView in item_app_info.xml
            appName = itemView.findViewById(R.id.packageName); // ID of TextView in item_app_info.xml
            appIcon = itemView.findViewById(R.id.appIcon); // ID of ImageView in item_app_info.xml
        }
    }

    public Set<String> getSelectedApps() {
        return selectedApps;
    }

    public void setSelectedApps(Set<String> selectedApps) {
        this.selectedApps = selectedApps;
        applyFilter();
    }

    public void setNameQuery(String query) {
        nameQuery = query == null ? "" : query.trim().toLowerCase(Locale.getDefault());
        applyFilter();
    }

    public void setOnlyIncluded(boolean onlyIncluded) {
        this.onlyIncluded = onlyIncluded;
        applyFilter();
    }

    private void applyFilter() {
        List<AppInfo> filtered = new ArrayList<>();
        for (AppInfo app : fullList) {
            if (onlyIncluded && !selectedApps.contains(app.getPackageName())) {
                continue;
            }
            if (!nameQuery.isEmpty()) {
                String human = app.getHumanName() == null ? "" : app.getHumanName().toLowerCase(Locale.getDefault());
                String pkg = app.getPackageName() == null ? "" : app.getPackageName().toLowerCase(Locale.getDefault());
                if (!human.contains(nameQuery) && !pkg.contains(nameQuery)) {
                    continue;
                }
            }
            filtered.add(app);
        }
        appInfoList = filtered;
        notifyDataSetChanged();
    }
}
