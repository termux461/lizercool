package space.lizercool.vpn;

import android.annotation.SuppressLint;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.VpnService;
import android.os.Build;
import android.provider.Settings;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.widget.Toast;

public final class VpnTileService extends TileService {
    private final TunnelService.Observer observer = state -> updateTile();
    private boolean listening;

    @Override public void onStartListening() {
        super.onStartListening();
        if (!listening) TunnelService.observe(observer);
        listening = true;
        updateTile();
    }

    @Override public void onStopListening() {
        listening = false;
        TunnelService.removeObserver(observer);
        super.onStopListening();
    }

    @Override public void onDestroy() {
        listening = false;
        TunnelService.removeObserver(observer);
        super.onDestroy();
    }

    @Override public void onClick() {
        super.onClick();
        if (TunnelService.stopQueued() || TunnelService.state == TunnelService.State.STOPPING) return;
        boolean stop = wantsStop();
        Runnable action = () -> {
            if (TunnelService.stopQueued() || stop != wantsStop()) return;
            toggle(stop);
        };
        if (isLocked()) unlockAndRun(action);
        else action.run();
    }

    private boolean wantsStop() {
        return TunnelService.connectQueued() || TunnelService.hasConnectionRequest()
            || switch (TunnelService.state) {
                case BLOCKED, PROTECTING, WAITING -> true;
                default -> false;
            };
    }

    private void toggle(boolean stop) {
        try {
            if (stop) {
                if (TunnelService.systemAlwaysOn()) open(new Intent(Settings.ACTION_VPN_SETTINGS));
                else TunnelService.disconnect(this);
            } else if (!new SessionStore(this).hasSavedSession() || VpnService.prepare(this) != null) {
                openApp();
            } else {
                TunnelService.connectSaved(this);
            }
        } catch (IllegalStateException | SecurityException unavailable) {
            openApp();
        }
        updateTile();
    }

    private void openApp() {
        open(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }

    // The PendingIntent overload was introduced in API 34. Older SDKs require the Intent overload.
    @SuppressLint("StartActivityAndCollapseDeprecated")
    private void open(Intent intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
            } else {
                startActivityAndCollapse(intent);
            }
        } catch (ActivityNotFoundException | IllegalStateException | SecurityException unavailable) {
            Toast.makeText(this, R.string.vpn_tile_open_app, Toast.LENGTH_SHORT).show();
        }
    }

    private void updateTile() {
        if (!listening) return;
        Tile tile = getQsTile();
        if (tile == null) return;
        TunnelService.State state = TunnelService.state;
        if (TunnelService.stopQueued()) state = TunnelService.State.STOPPING;
        else if (TunnelService.connectQueued() && (state == TunnelService.State.OFF || state == TunnelService.State.FAILED)) {
            state = TunnelService.State.STARTING;
        }
        String label = getString(R.string.vpn_tile_label);
        String status = getString(switch (state) {
            case OFF -> R.string.vpn_tile_off;
            case STARTING -> R.string.vpn_tile_starting;
            case CONNECTED -> R.string.vpn_tile_connected;
            case RECONNECTING -> R.string.vpn_tile_waiting;
            case WAITING -> TunnelService.hasConnectionRequest() ? R.string.vpn_tile_waiting : R.string.vpn_tile_unconfirmed;
            case PROTECTING -> R.string.vpn_tile_protecting;
            case BLOCKED -> R.string.vpn_tile_blocked;
            case STOPPING -> R.string.vpn_tile_stopping;
            case FAILED -> R.string.vpn_tile_failed;
        });
        tile.setState(switch (state) {
            case OFF, FAILED -> Tile.STATE_INACTIVE;
            case STOPPING -> Tile.STATE_UNAVAILABLE;
            default -> Tile.STATE_ACTIVE;
        });
        if (Build.VERSION.SDK_INT >= 29) {
            tile.setLabel(label);
            tile.setSubtitle(status);
        } else {
            tile.setLabel(getString(R.string.vpn_tile_accessibility, label, status));
        }
        if (Build.VERSION.SDK_INT >= 30) {
            tile.setContentDescription(label);
            tile.setStateDescription(status);
        } else {
            tile.setContentDescription(getString(R.string.vpn_tile_accessibility, label, status));
        }
        tile.updateTile();
    }
}
