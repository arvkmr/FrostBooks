package com.krossreg.krossbooksmanagerplayer

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.navigation.findNavController
import androidx.navigation.ui.AppBarConfiguration
import androidx.navigation.ui.setupWithNavController
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.krossreg.krossbooksmanagerplayer.core.db.AudioDatabase
import com.krossreg.krossbooksmanagerplayer.core.LibraryBuilderSAF
import com.krossreg.krossbooksmanagerplayer.core.db.AudioRepository
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel


class MainActivity : AppCompatActivity() {

    lateinit var database: AudioDatabase
        private set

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

        database = AudioDatabase.getDatabase(this)



        if ( ContextCompat.checkSelfPermission( this, Manifest.permission.WRITE_EXTERNAL_STORAGE ) != PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission( this, Manifest.permission.READ_EXTERNAL_STORAGE ) != PackageManager.PERMISSION_GRANTED ) {

            ActivityCompat.requestPermissions(
                this, arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                ), 1001 )
        }
        else {
            val sharedPref = this.getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
            val baseUri = sharedPref.getString(getString(R.string.books_directory), "")

            val repository = AudioRepository(database.getAudioBookDao(), database.getAudioFileDao(), database.getBookmarkDao(), database.getCollectionDao())
            if (!baseUri.isNullOrEmpty()) {
                val base: Uri = Uri.parse(baseUri)
                // Check if we still have persisted permission to access this URI
                val hasPermission = contentResolver.persistedUriPermissions.any { it.uri == base && (it.isReadPermission || it.isWritePermission) }
                if (hasPermission) {
                    try {
                        LibraryBuilderSAF(base, applicationContext, repository)
                    } catch (e: SecurityException) {
                        selectFolderForResult()
                    }
                } else {
                    selectFolderForResult()
                }
            } else {
                selectFolderForResult()
            }
        }

    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        if(requestCode == 1001) {

            selectFolderForResult()

        }
    }


    private var resultLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            // There are no request codes
            result?.data?.also { it1 ->

                val database by lazy { AudioDatabase.getDatabase(this) }
                val repository by lazy { AudioRepository( database.getAudioBookDao() , database.getAudioFileDao(), database.getBookmarkDao(), database.getCollectionDao() ) }
                //dumpDirData(it.data)
                it1.data?.let {

                    val takeFlags: Int = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    contentResolver.takePersistableUriPermission(it, takeFlags)

                    val sharedPref = this.getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
                    sharedPref.edit().putString(getString(R.string.books_directory), it.toString()).apply()
                    LibraryBuilderSAF(it, applicationContext, repository) }
            }

        }
    }





    private fun selectFolderForResult() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        resultLauncher.launch(intent)
    }


}