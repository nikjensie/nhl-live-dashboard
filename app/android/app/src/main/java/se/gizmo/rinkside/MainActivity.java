package se.gizmo.rinkside;

import android.graphics.Color;
import android.os.Bundle;
import android.view.View;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        registerPlugin(RinksidePlugin.class);
        super.onCreate(savedInstanceState);
        Channels.create(this);
        fitSystemBars();
        Updater.checkOnStart(this);
    }

    @Override
    public void onResume() {
        super.onResume();
        Updater.onResume(this);
    }

    @Override
    public void onStop() {
        super.onStop();
        Updater.onStop();
        // En nedladdad uppdatering installeras när appen lämnas, så att den inte avbryter
        Updater.installPending(this);
    }

    /** Sidan ritas mellan statusfältet och navigeringsfältet (och ovanför tangentbordet). */
    private void fitSystemBars() {
        getWindow().getDecorView().setBackgroundColor(Color.parseColor("#0b0f14"));
        // Ingen grå slöja bakom systemfälten: bakgrunden är redan mörk
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            getWindow().setStatusBarContrastEnforced(false);
            getWindow().setNavigationBarContrastEnforced(false);
        }
        WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView()).setAppearanceLightStatusBars(false);
        WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView()).setAppearanceLightNavigationBars(false);
        View root = getWindow().getDecorView();
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            Insets ime = insets.getInsets(WindowInsetsCompat.Type.ime());
            v.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, ime.bottom));
            return WindowInsetsCompat.CONSUMED;
        });
    }
}
