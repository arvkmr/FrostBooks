package com.krossreg.krossbooksmanagerplayer

import android.Manifest
import android.R.attr
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.util.Log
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
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import android.content.ContentResolver
import com.google.android.material.internal.ContextUtils.getActivity
import java.util.*
import android.R.id
import android.content.ContentValues.TAG
import com.google.gson.JsonElement
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.lang.Exception
import java.lang.RuntimeException
import java.net.URI
import android.R.attr.path
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat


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

        val database by lazy { AudioDatabase.getDatabase(this) }
        val repository by lazy { AudioRepository( database.getAudioBookDao() , database.getAudioFileDao() ) }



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
            val baseUri = sharedPref.getString(getString(R.string.books_directory),"");

            if(baseUri != ""){
                selectFolderForResult()
            }
            else {
                val base:Uri = Uri.parse(baseUri)
                LibraryBuilder(base, applicationContext, repository)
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
                val repository by lazy { AudioRepository( database.getAudioBookDao() , database.getAudioFileDao() ) }
                //dumpDirData(it.data)
                it1.data?.let {

                    val takeFlags: Int = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    contentResolver.takePersistableUriPermission(it, takeFlags)
                    
                    val sharedPref = this.getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
                    sharedPref.edit().putString(getString(R.string.books_directory), it.toString()).apply()
                    LibraryBuilder(it, applicationContext, repository) }
            }

        }
    }





    private fun selectFolderForResult() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        resultLauncher.launch(intent)
    }


}