package dev.composestate.analyzer

import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtAnnotated
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtEnumEntry
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtFunctionType
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNullableType
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtTypeAlias
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtUserType

internal data class RenderTarget(val name: String, val functions: List<KtNamedFunction>)

internal class SourceIndex(files: List<SourceFile>) {
    private val sources = files.associateBy { it.psi }
    private val declarations = files.flatMap { file -> file.psi.declarations.flatMap(::withMembers) }
    private val classifiers = declarations.filterIsInstance<KtNamedDeclaration>()
        .filter { it is KtTypeAlias || it is KtClassOrObject && it !is KtEnumEntry }
        .groupBy { it.fqName?.asString() }
    private val functions = declarations.filterIsInstance<KtNamedFunction>().groupBy { it.fqName?.asString() }
    val composables = files.flatMap { file ->
        PsiTreeUtil.collectElementsOfType(file.psi, KtNamedFunction::class.java)
            .filter { isComposable(it) }
            .sortedBy { it.textOffset }
    }

    private val subtypes by lazy {
        val children = mutableMapOf<String, MutableSet<String>>()
        for ((name, definitions) in classifiers) {
            val declaration = definitions.singleOrNull() as? KtClassOrObject ?: continue
            if (name == null) continue
            for (parent in declaration.superTypeListEntries.flatMap { outerModelTypes(it.typeReference) }) {
                children.getOrPut(parent) { sortedSetOf() }.add(name)
            }
        }
        children
    }

    fun point(element: PsiElement): SourcePoint =
        sources.getValue(element.containingFile as KtFile).point(element)

    fun qualifiedName(function: KtNamedFunction): String =
        function.fqName?.asString() ?: listOfNotNull(
            function.containingKtFile.packageFqName.asString().ifEmpty { null },
            function.name,
        ).joinToString(".")

    fun parameter(parameter: KtParameter) = Parameter(
        parameter.name.orEmpty(),
        parameter.typeReference?.text,
        parameter.defaultValue?.text,
        functionType(parameter.typeReference) != null,
        modelTypes(parameter.typeReference),
    )

    fun isComposable(owner: KtAnnotated): Boolean = hasAnnotation(owner, setOf(composeAnnotation))

    fun isPreview(function: KtNamedFunction): Boolean = hasAnnotation(function, previewAnnotations)

    fun composableParameter(parameter: KtParameter): Boolean {
        val type = parameter.typeReference ?: return false
        return isComposable(type)
    }

    fun renderTarget(call: KtCallExpression, name: String): RenderTarget? {
        val resolved = resolveName(name, call) { it in functions || libraryRenderName(it) } ?: return null
        val declarations = functions[resolved].orEmpty()
        if (declarations.isNotEmpty() && !declarations.all(::isComposable)) return null
        return RenderTarget(resolved, declarations)
    }

    fun modelsFor(roots: List<String>): List<StateModel> {
        val found = mutableMapOf<String, StateModel>()
        val pending = ArrayDeque(roots.distinct())
        while (pending.isNotEmpty()) {
            val name = pending.removeFirst()
            if (name in found) continue
            val declaration = classifiers[name]?.singleOrNull() as? KtClassOrObject ?: continue
            val constructorProperties = declaration.primaryConstructorParameters
                .filter { it.hasValOrVar() }
                .map { property ->
                    StateMember(
                        property.name.orEmpty(),
                        property.typeReference?.text,
                        property.defaultValue?.text,
                        getter = null,
                        modelTypes(property.typeReference),
                    )
                }
            val bodyProperties = declaration.declarations.filterIsInstance<KtProperty>().map { property ->
                StateMember(
                    property.name.orEmpty(),
                    property.typeReference?.text,
                    property.initializer?.text,
                    property.getter?.bodyExpression?.text,
                    modelTypes(property.typeReference),
                )
            }
            val members = constructorProperties + bodyProperties
            val kind = modelKind(declaration)
            val variants = if (kind in sealedKinds) subtypes[name].orEmpty().toList() else emptyList()
            found[name] = StateModel(
                name,
                kind,
                point(declaration),
                members,
                variants,
                declaration.declarations.filterIsInstance<KtEnumEntry>().mapNotNull { it.name },
            )
            pending.addAll(variants)
            pending.addAll(members.flatMap { it.modelTypes })
        }
        return found.values.sortedBy { it.qualifiedName }
    }

    private fun functionType(type: KtTypeReference?): KtFunctionType? = when (val element = type?.typeElement) {
        is KtFunctionType -> element
        is KtNullableType -> element.innerType as? KtFunctionType
        else -> null
    }

    fun modelTypes(type: KtTypeReference?): List<String> = modelTypes(type, emptySet())

    private fun modelTypes(type: KtTypeReference?, aliases: Set<String>): List<String> {
        if (type == null) return emptyList()
        return PsiTreeUtil.collectElementsOfType(type, KtUserType::class.java)
            .filter { (it.parent as? KtUserType)?.qualifier !== it }
            .flatMap { resolveModel(it, aliases) }
            .distinct()
    }

    private fun outerModelTypes(type: KtTypeReference?): List<String> =
        (type?.typeElement as? KtUserType)?.let { resolveModel(it, emptySet()) }.orEmpty()

    private fun resolveModel(type: KtUserType, aliases: Set<String>): List<String> {
        val name = resolveName(userTypeName(type), type) { it in classifiers } ?: return emptyList()
        return when (val declaration = classifiers[name]?.singleOrNull()) {
            is KtClassOrObject -> listOf(name)
            is KtTypeAlias -> if (name in aliases) emptyList() else modelTypes(declaration.getTypeReference(), aliases + name)
            else -> emptyList()
        }
    }

    private fun userTypeName(type: KtUserType): String =
        listOfNotNull(type.qualifier?.let(::userTypeName), type.referencedName).joinToString(".")

    private fun hasAnnotation(owner: KtAnnotated, names: Set<String>): Boolean =
        owner.annotationEntries.any { annotation ->
            val type = annotation.typeReference?.typeElement as? KtUserType ?: return@any false
            resolvesToAnnotation(type, names, emptySet())
        }

    private fun resolvesToAnnotation(type: KtUserType, names: Set<String>, aliases: Set<String>): Boolean {
        val name = resolveName(userTypeName(type), type) { it in names || it in classifiers } ?: return false
        if (name in names) return true
        if (name in aliases) return false
        val alias = classifiers[name]?.singleOrNull() as? KtTypeAlias ?: return false
        val target = alias.getTypeReference()?.typeElement as? KtUserType ?: return false
        return resolvesToAnnotation(target, names, aliases + name)
    }

    private fun resolveName(name: String, element: PsiElement, exists: (String) -> Boolean): String? {
        if (name.isEmpty()) return null
        if ('.' in name && exists(name)) return name
        val file = element.containingFile as KtFile
        val shortName = name.substringBefore('.')
        val suffix = name.removePrefix(shortName)
        for (scope in generateSequence(element.parent) { it.parent }.filterIsInstance<KtClassOrObject>()) {
            val nested = scope.fqName?.asString()?.let { "$it.$name" }
            if (nested != null && exists(nested)) return nested
        }
        val imports = file.importDirectives.mapNotNull { it.importPath }
        val explicit = imports.filter { !it.isAllUnder && it.importedName?.asString() == shortName }
        if (explicit.isNotEmpty()) {
            return explicit.map { it.fqName.asString() + suffix }.distinct().filter(exists).singleOrNull()
        }
        val packageName = file.packageFqName.asString()
        val inPackage = if (packageName.isEmpty()) name else "$packageName.$name"
        if (exists(inPackage)) return inPackage
        return imports.filter { it.isAllUnder }.map { "${it.fqName.asString()}.$name" }
            .distinct().filter(exists).singleOrNull()
    }

    private fun withMembers(declaration: KtDeclaration): List<KtDeclaration> =
        listOf(declaration) + (declaration as? KtClassOrObject)?.declarations.orEmpty().flatMap(::withMembers)

    private fun modelKind(declaration: KtClassOrObject): ModelKind = when {
        declaration is KtObjectDeclaration && declaration.hasModifier(KtTokens.DATA_KEYWORD) -> ModelKind.DATA_OBJECT
        declaration is KtObjectDeclaration -> ModelKind.OBJECT
        declaration is KtClass && declaration.isEnum() -> ModelKind.ENUM
        declaration is KtClass && declaration.hasModifier(KtTokens.SEALED_KEYWORD) ->
            if (declaration.isInterface()) ModelKind.SEALED_INTERFACE else ModelKind.SEALED_CLASS
        declaration is KtClass && declaration.isData() -> ModelKind.DATA_CLASS
        declaration is KtClass && declaration.isInterface() -> ModelKind.INTERFACE
        else -> ModelKind.CLASS
    }

    private fun libraryRenderName(name: String): Boolean =
        name.substringBeforeLast('.') in libraryPackages && name.substringAfterLast('.') in libraryComponents

    private companion object {
        const val composeAnnotation = "androidx.compose.runtime.Composable"
        val previewAnnotations = setOf(
            "androidx.compose.ui.tooling.preview.Preview",
            "org.jetbrains.compose.ui.tooling.preview.Preview",
        )
        val sealedKinds = setOf(ModelKind.SEALED_CLASS, ModelKind.SEALED_INTERFACE)
        val libraryPackages = setOf(
            "androidx.compose.foundation", "androidx.compose.foundation.layout",
            "androidx.compose.foundation.lazy", "androidx.compose.foundation.lazy.grid",
            "androidx.compose.material", "androidx.compose.material3", "androidx.compose.ui.window",
            "androidx.compose.animation",
        )
        val libraryComponents = setOf(
            "Box", "BoxWithConstraints", "Column", "Row", "Spacer", "Text", "BasicText",
            "Image", "Icon", "Button", "IconButton", "TextButton", "OutlinedButton",
            "TextField", "OutlinedTextField", "BasicTextField", "Checkbox", "Switch", "RadioButton",
            "Card", "Surface", "Scaffold", "TopAppBar", "AlertDialog", "Dialog", "Popup",
            "DropdownMenu", "DropdownMenuItem", "CircularProgressIndicator", "LinearProgressIndicator",
            "LazyColumn", "LazyRow", "LazyVerticalGrid", "LazyHorizontalGrid", "AnimatedVisibility",
            "AnimatedContent", "Crossfade", "MaterialTheme",
        )
    }
}
