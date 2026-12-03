# Keep the embedded gateway binary untouched.
-keep class go.ninerouter.app.** { *; }

# The account menu forces item icons through appcompat's MenuPopupHelper by
# reflection (AppHostActivity.showAccountMenu): it reads PopupMenu's private
# mPopup field and calls setForceShowIcon before inflate. R8 would rename the
# private field, and the only symptom is a release build whose account menu
# silently loses its row icons — the JVM tests run unminified code and cannot
# see it. Keep the field name and the switch the reflection lands on.
-keepclassmembers class androidx.appcompat.widget.PopupMenu {
    <fields>;
}
-keepclassmembers class androidx.appcompat.view.menu.MenuPopupHelper {
    public void setForceShowIcon(boolean);
}
