package mirujam.nekomemo.data.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import androidx.room.withTransaction
import mirujam.nekomemo.data.local.NekoMemoDatabase
import mirujam.nekomemo.data.local.dao.CategoryBankCount
import mirujam.nekomemo.data.local.dao.CategoryDao
import mirujam.nekomemo.data.local.dao.QuestionBankDao
import mirujam.nekomemo.data.local.entity.CategoryEntity
import mirujam.nekomemo.data.mapper.toDomainModel
import mirujam.nekomemo.data.mapper.toDomainCategoryModels
import mirujam.nekomemo.domain.model.Category
import mirujam.nekomemo.domain.validator.DataValidator
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CategoryRepository @Inject constructor(
    private val categoryDao: CategoryDao,
    private val questionBankDao: QuestionBankDao,
    private val database: NekoMemoDatabase
) {

    fun getAllCategories(): Flow<List<Category>> =
        categoryDao.getAllCategories().map { it.toDomainCategoryModels() }

    suspend fun getAllCategoriesSync(): List<Category> =
        categoryDao.getAllCategoriesSync().map { it.toDomainModel() }

    suspend fun getCategoryById(id: Long): Category? =
        categoryDao.getCategoryById(id)?.toDomainModel()

    suspend fun getCategoryByName(name: String): Category? =
        categoryDao.getCategoryByName(name)?.toDomainModel()

    fun isReservedCategoryName(name: String): Boolean {
        return name.uppercase() == Category.DEFAULT_CATEGORY_NAME
    }

    suspend fun addCategory(name: String): Result<Long> {
        val trimmedName = name.trim()
        if (!DataValidator.isCategoryValid(trimmedName)) {
            return Result.failure(IllegalArgumentException("Invalid category name"))
        }
        if (isReservedCategoryName(trimmedName)) {
            return Result.failure(IllegalArgumentException("Cannot use reserved category name"))
        }
        val existing = categoryDao.getCategoryByName(trimmedName)
        if (existing != null) {
            return Result.success(existing.id)
        }
        return try {
            Result.success(categoryDao.insertCategory(CategoryEntity(name = trimmedName)))
        } catch (e: Exception) {
            // 并发插入同名分类时唯一索引会抛约束异常，回查后按已存在处理，避免崩溃
            val insertedByOther = categoryDao.getCategoryByName(trimmedName)
            if (insertedByOther != null) {
                Result.success(insertedByOther.id)
            } else {
                Timber.w(e, "Failed to insert category '$trimmedName'")
                Result.failure(e)
            }
        }
    }

    suspend fun renameCategory(categoryId: Long, newName: String): Result<Unit> {
        val trimmedNewName = newName.trim()
        if (!DataValidator.isCategoryValid(trimmedNewName)) {
            return Result.failure(IllegalArgumentException("Invalid category name"))
        }
        if (isReservedCategoryName(trimmedNewName)) {
            return Result.failure(IllegalArgumentException("Cannot use reserved category name"))
        }
        val existingWithNewName = categoryDao.getCategoryByName(trimmedNewName)
        if (existingWithNewName != null && existingWithNewName.id != categoryId) {
            return Result.failure(IllegalArgumentException("Category name already exists"))
        }
        val category = categoryDao.getCategoryById(categoryId) ?: return Result.failure(IllegalArgumentException("Category not found"))
        if (category.name == Category.DEFAULT_CATEGORY_NAME) {
            return Result.failure(IllegalArgumentException("Cannot rename default category"))
        }
        categoryDao.updateCategory(category.copy(name = trimmedNewName))
        return Result.success(Unit)
    }

    suspend fun deleteCategory(categoryId: Long): Result<Unit> = database.withTransaction {
        val category = categoryDao.getCategoryById(categoryId) ?: return@withTransaction Result.failure(IllegalArgumentException("Category not found"))
        if (category.name == Category.DEFAULT_CATEGORY_NAME) {
            return@withTransaction Result.failure(IllegalArgumentException("Cannot delete default category"))
        }
        val general = categoryDao.getCategoryByName(Category.DEFAULT_CATEGORY_NAME)
        if (general != null && general.id != categoryId) {
            questionBankDao.reassignCategory(oldCategoryId = categoryId, newCategoryId = general.id)
        }
        categoryDao.deleteCategory(category)
        Result.success(Unit)
    }

    suspend fun getBankCountByCategoryId(categoryId: Long): Int =
        categoryDao.getBankCountByCategoryId(categoryId)

    fun getBankCountsByCategory(): Flow<List<CategoryBankCount>> =
        questionBankDao.getBankCountsByCategory()

    suspend fun ensureDefaultCategory() {
        if (categoryDao.getCategoryCount() == 0) {
            categoryDao.insertCategory(CategoryEntity(name = Category.DEFAULT_CATEGORY_NAME))
        }
    }
}
