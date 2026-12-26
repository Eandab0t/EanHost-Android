package com.eandab0t.eanhost

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import com.eandab0t.eanhost.ui.FilesFragment
import com.eandab0t.eanhost.ui.HomeFragment
import com.eandab0t.eanhost.ui.HubFragment
import com.eandab0t.eanhost.ui.ServersFragment
import com.eandab0t.eanhost.ui.TerminalFragment

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        if (savedInstanceState == null) {
            show(HomeFragment())
        }

        findViewById<com.google.android.material.bottomnavigation.BottomNavigationView>(R.id.bottom_nav)
            .setOnItemSelectedListener { item ->
                val frag: Fragment = when (item.itemId) {
                    R.id.nav_home -> HomeFragment()
                    R.id.nav_servers -> ServersFragment()
                    R.id.nav_terminal -> TerminalFragment()
                    R.id.nav_files -> FilesFragment()
                    R.id.nav_hub -> HubFragment()
                    else -> HomeFragment()
                }
                show(frag)
                true
            }
    }

    private fun show(f: Fragment) {
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragment_container, f)
            .commit()
    }
}
