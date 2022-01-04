package com.krossreg.krossbooksmanagerplayer

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Environment
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.lifecycle.Observer
import androidx.navigation.findNavController
import androidx.navigation.ui.AppBarConfiguration
import androidx.navigation.ui.setupWithNavController
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.krossreg.krossbooksmanagerplayer.core.db.AudioDatabase
import com.krossreg.krossbooksmanagerplayer.core.LibraryBuilder
import com.krossreg.krossbooksmanagerplayer.core.db.AudioRepository
import com.obsez.android.lib.filechooser.ChooserDialog


class MainActivity : AppCompatActivity() {




    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        PlayerInstance.initialize(applicationContext)

        val navView: BottomNavigationView = findViewById(R.id.nav_view)

        val navController = findNavController(R.id.nav_host_fragment)
        // Passing each menu ID as a set of Ids because each
        // menu should be considered as top level destinations.
        val appBarConfiguration = AppBarConfiguration(setOf(
            R.id.navigation_home, R.id.navigation_bookshelf, R.id.navigation_bookmark, R.id.navigation_settings
        ))
      //  setupActionBarWithNavController(navController, appBarConfiguration)
        navView.setupWithNavController(navController)
        //to ask for user permission to access  storage on their phone
        ActivityCompat.requestPermissions(
            this, arrayOf(
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ), 1
        )

        val sharedPref = this.getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
        val dir = sharedPref.getString(getString(R.string.books_directory),"");
        val database by lazy { AudioDatabase.getDatabase(this) }
        val repository by lazy { AudioRepository( database.getAudioBookDao() , database.getAudioFileDao() ) }


        // Move to somewhere else
        if(dir == ""){
            ChooserDialog(this@MainActivity)
                .withFilter(true, false)
                .withStartFile( Environment.getExternalStorageDirectory().absolutePath) // to handle the result(s)
                .withChosenListener { path, pathFile ->

                    sharedPref.edit().putString(getString(R.string.books_directory), path).apply()
                    repository.books.observe(this, Observer {
                        repository.books.value!!
                        LibraryBuilder(path, repository)
                    })


                }
                .build()
                .show()
        }


    }





    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }

/**

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        if(requestCode == 1) {

            selectFolderForResult()

        }
    }


    private var resultLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            // There are no request codes
            result?.data?.also { uri ->

                val database by lazy { AudioDatabase.getDatabase(this) }
                val repository by lazy { AudioRepository( database.getAudioBookDao() , database.getAudioFileDao() ) }

                //LibraryBuilder(, repository)
            }

        }
    }

    private fun selectFolderForResult() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        resultLauncher.launch(intent)
    }

    **/
}